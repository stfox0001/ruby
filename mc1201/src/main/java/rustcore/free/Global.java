package rustcore.free;

import com.mojang.logging.LogUtils;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.slf4j.Logger;

/**
 * The Server thread's loop. With mode {@code window} (the default with -Druby.regions=free) the call
 * of tickServer in runServer comes here, and one global tick is:
 * <ol>
 * <li>STOP: all regions park at their next safe point. While it waits, the Server thread keeps serving chunk steps.
 * <li>Window, with all regions stopped: the window queue, then the original tickServer. In there each level keeps only its global
 * parts (border, weather, time, sleep, raids, custom spawners, dragon fight); block and fluid ticks, chunk ticking, block events,
 * entities, block entities, the chunk system and entity management are left out (rustcore.mixin.free.ServerLevelMixin).
 * <li>Release.
 * <li>The region ticks. In window mode they run one after another on the Server thread, outside the
 * window and through the gate (a tick, units, steps), as pool threads do in free mode.
 * <li>Chunk part, without STOP: ServerChunkCache.tick(haveTime, false), which skips tickChunks, and entity management.
 * </ol>
 * Then the original waitUntilNextTick, which polls chunk work; the head of the chunk executor's pollTask runs queued steps first.
 *
 * <p>Chunk work that touches land runs as a step of the Server thread that enters the owner region of its section:
 * the async bodies of protoChunkToFullChunk, prepareTickingChunk and its sending part, scheduleUnload, onFullChunkStatusChange and
 * ChunkMap.save. A step runs at once if its owner can be entered and no older step of its section waits; otherwise it is queued.
 * The region tick on the Server thread is its "mate": a step may pass it, because both run on the same thread (in the original
 * these bodies also run in the middle of an entity, inside managedBlock or a ticket update).
 *
 * <p>In free modded mode (-Druby.free.window=park restores the full-park window): the window
 * no longer always waits for every region's tick end. If every region parks within the grace (-Druby.free.windowGrace, 5 ms) the window
 * is the full one as before; light loads and a single region always take that path. If StopRule and the budget allow it, every region is held by a STOP at its next
 * safe point (item yields); those already at their tick end count as parked, the others as stopped mid-tick. The window then
 * runs as before (mods see a world where nothing runs), but the tick-boundary upkeep (mail, land changes, eligible chunks, reseed) is
 * done only for parked regions (the mob cap counts for all: nobody reads them at a safe point); a region stopped too long gets an owed
 * park. A full park is still used in lockstep, while a reload started off the Server thread or an isolated region's report is pending,
 * after a pins change, with cells or Carpet's spawn tracking, and on demand for a save or a reload on the Server thread (fullParkNow). StopBudget spaces requests by measured cost.
 */
public final class Global implements Units {
    static final Logger LOG = LogUtils.getLogger();
    /** Mode free is on (the default with -Druby.regions=free): region ticks on pool threads, each region on its own clock. */
    public static final boolean THREADS = Free.ON && "free".equals(Free.MODE);
    /** Window or free mode: the window loop instead of the region phase inside the level tick (mode turn). */
    public static final boolean WINDOW = Free.ON && ("window".equals(Free.MODE) || THREADS);
    /** Pool threads in free mode. */
    static final int POOL = Math.max(1, Integer.getInteger(rustcore.RubyProperties.key("ruby.free.threads"), 14));
    /** Time for the window queue per window. */
    private static final long QUEUE_BUDGET_NS = Long.getLong(rustcore.RubyProperties.key("ruby.free.queueMs"), 10L) * 1_000_000L;
    /** A STOP that is not granted after this long is a bug in window mode (nothing else runs); the server stops with the gate's waits. */
    private static final long STOP_LIMIT_NS = 60_000_000_000L;
    /**
     * The longest park of the Server thread's wait loops (window park, shutdown). What it waits for unparks it: gate changes
     * (Gate.serverWaits), queued steps (Steps.add), chunk tasks (BlockableEventLoop.tell), a failed region (fail, Isolate.failed); the
     * park only bounds a missed wake. Windows rounds shorter parks up to 1 ms anyway.
     */
    private static final long WAIT_PARK_NS = 1_000_000L;
    /**
     * The Server thread's wait for the park ends as a hang only after this long without progress (-Druby.free.parkLimitMs,
     * default 60000, the original's max-tick-time), or after {@link #PARK_MAX_NS} in all. Progress: the regions' steps (RegionWatchdog),
     * the gate's grants and the chunk steps served. Without the region watchdog (stallMs=0) there are no steps, and the wait keeps the fixed
     * limit of {@link #STOP_LIMIT_NS}.
     */
    private static final long PARK_LIMIT_NS = Math.max(1L, Long.getLong(rustcore.RubyProperties.key("ruby.free.parkLimitMs"), 60_000L)) * 1_000_000L;
    /** The longest wait for the park even with progress (-Druby.free.parkMaxMs, default 600000; 0 = no cap). */
    private static final long PARK_MAX_NS = Math.max(0L, Long.getLong(rustcore.RubyProperties.key("ruby.free.parkMaxMs"), 600_000L)) * 1_000_000L;
    /** A wait with progress that lasts this long is logged, and again after as long. */
    private static final long PARK_NOTE_NS = 10_000_000_000L;
    /** While the regions make progress, the original's next-tick time is kept at most this far behind (ServerTimes.keepAlive). */
    static final long KEEP_BEHIND_MS = 10_000L;
    private static volatile Global current;

    final MinecraftServer server;
    final Thread thread;
    public final Steps steps = new Steps();
    public final Gate gate;
    /** The context of the region ticks; on the Server thread in window mode. */
    final Ctx turn = new Ctx("Turn", false);
    public final WindowQueue queue = new WindowQueue();
    /** Region scheduler in free mode. */
    Scheduler scheduler;
    /** True while the Server thread loop of free mode runs: tasks for the server go to the window queue. */
    volatile boolean looping;
    /**
     * fix: true from the start of the region threads until they ended at stop. While true, a thread that does not hold a region does
     * not write its tick maps (RegionTicks mailbox, {@link #mayWrite}).
     */
    volatile boolean regionsRun;
    /**
     * Server thread only: inside the window of free mode. The Server thread may touch any region now (it holds every region parked at its
     * tick end, or the STOP with some regions stopped at a safe point mid-tick); no region thread runs a unit and none holds a
     * lane. What used to be "windowOpen" for the Server thread's own reads and writes (mailboxes, lanes, the level random, the window
     * queue, the foreign write net) is this. Whether land may change is {@link #landOpen}.
     */
    boolean globalOpen;
    /**
     * Server thread only: land may change in this window (FreeLevel.op applies a change at once, the queued ones are drained), but in a
     * window held by the STOP only for changes whose regions are all parked ({@link #parked}; LandQueue keeps the order). False in the
     * upgrade wait of {@link #fullParkNow}, where regions run.
     */
    boolean landOpen;

    // The window under a STOP at safe points.

    /**
     * -Druby.free.window=stop (default) or park (full-park window). Lockstep is always park. As the other switches
     * (FreeSwitches): off/false/0/no also mean park, on/true/1/yes stop, and any other value is reported and gives park, so a mistyped
     * value never leaves the new path on unnoticed.
     */
    static final boolean STOP_WINDOW = windowStop();
    /** -Druby.free.windowGrace=ms (default 5): how long the window waits for every region's tick end before it asks the STOP. */
    static final long GRACE_NS = Math.max(0L, Long.getLong(rustcore.RubyProperties.key("ruby.free.windowGrace"), 5L)) * 1_000_000L;
    /** -Druby.free.owedParkMs (default 250): a region stopped mid-tick without upkeep for longer gets an owed park. */
    static final long OWED_NS = Math.max(0L, Long.getLong(rustcore.RubyProperties.key("ruby.free.owedParkMs"), 250L)) * 1_000_000L;
    /** -Druby.free.stopBudget=percent (default 15): the share of a stopped region's time STOPs may take (StopBudget). */
    static final double STOP_SHARE = stopShare();
    private final StopBudget budget = new StopBudget(STOP_SHARE);
    /**
     * -Druby.free.stopRule=off asks the STOP after the grace whenever the budget allows.
     * Default: interrupt only an isolated straggler with cheap windows.
     */
    static final boolean STOP_RULE = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.stopRule"), "on").trim());
    private final StopRule stopRule = new StopRule();
    /** Regions stopped mid-tick in the current window (identity set), empty outside such a window and in a full one. Server thread. */
    private java.util.Set<Region> stopped = java.util.Set.of();
    /** Why the next window must be a full park (a pins change seen in a STOP window), or null. Server thread. */
    private String fullParkWhy;
    /**
     * Resource reloads (MinecraftServer.reloadResources) started off the Server thread and not finished yet: their apply runs later as a
     * server task in a window, which must then be a full park. A reload on the Server thread finishes inside the call (managedBlock), under
     * the upgrade of {@link #fullParkNow}, and is never counted here.
     */
    private static final java.util.concurrent.atomic.AtomicInteger RELOADS = new java.util.concurrent.atomic.AtomicInteger();
    // Window STOP report (-Druby.report=on), Server thread, since the last report.
    private long s2Grace, s2Full, s2Stop, s2StopEmpty, s2Upgrades, s2UpgradeNanos, s2Refused, s2StopLatency, s2StopLatencyMax, s2Mid, s2MidMax, s2Owed,
        s2Deferred, s2DeferredMax, s2WindowNanos, s2Declined;
    /** This global tick: the STOP was not asked because no region needed it (StopRule), or because of the budget. Server thread. */
    private boolean declinedNow, throttledNow;
    private final java.util.HashMap<String, Long> s2ParkWhy = new java.util.HashMap<>();
    private long s2Since = System.nanoTime();

    private static boolean windowStop() {
        String raw = System.getProperty(rustcore.RubyProperties.key("ruby.free.window"));
        if (raw == null) return true;
        switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "", "stop", "on", "true", "1", "yes":
                return true;
            case "park", "off", "false", "0", "no":
                return false;
            default:
                LOG.warn("[free] unknown value -Druby.free.window={}: the full park is used (accepted: stop, park)", raw);
                return false;
        }
    }

    private static double stopShare() {
        String v = System.getProperty(rustcore.RubyProperties.key("ruby.free.stopBudget"), "15").trim();
        if (v.endsWith("%")) v = v.substring(0, v.length() - 1).trim();
        double share;
        try {
            share = Double.parseDouble(v) / 100.0;
        } catch (NumberFormatException e) {
            share = Double.NaN;
        }
        // NaN and the infinities parse but would turn the budget off (StopBudget casts the gap to 0): handled as a parse error.
        if (!Double.isFinite(share)) {
            LOG.warn("[free] -Druby.free.stopBudget={} is not a percent; using 15", v);
            return 0.15;
        }
        return share;
    }

    /** A window held by the STOP with regions stopped mid-tick is open (Server thread). */
    boolean stopWindow() {
        return !stopped.isEmpty();
    }

    /** Is this region parked at its tick end in the current window (always true in a full window and for VOID)? */
    boolean parked(Region r) {
        return !stopped.contains(r);
    }

    /** Are all these regions parked in the current window? */
    boolean allParked(java.util.Collection<Region> rs) {
        if (stopped.isEmpty()) return true;
        for (Region r : rs) if (stopped.contains(r)) return false;
        return true;
    }

    /** The next window must be a full park (Server thread; a pins change seen in a window held by the STOP). */
    void fullParkNext(String why) {
        if (fullParkWhy == null) fullParkWhy = why;
    }

    /**
     * Why this global tick's window may not use the STOP, or null if it may. Lockstep always parks (bit for bit); so do the flag,
     * the scheduler's lockstep test mode, cells (their presence counts on the per-level visible queue, which a partial count would leave
     * stale for a stopped region), Carpet's spawn tracking (its window cycle sums every region's chunks), a pending isolated region (its
     * window saves the level), a pending resource reload started off the Server thread (its apply runs in a window), a pins change seen
     * in an earlier window, and a server with fewer than two regions (nothing to decouple: today's path unchanged).
     */
    private String parkOnly() {
        if (!STOP_WINDOW) return "flag";
        if (Lockstep.on() || scheduler.lockstep) return "lockstep";
        if (rustcore.region.FreeCells.ON) return "cells";
        if (Carpet.SPAWN_TRACKING) return "carpet";
        if (Isolate.hasPending()) return "isolate";
        if (RELOADS.get() > 0) return "reload";
        if (fullParkWhy != null) return fullParkWhy;
        if (lastLive.size() < 2) return "one region";
        if (STOP_RULE) {
            if (!stopRule.cheap(Scheduler.PERIOD)) return "window cost or recovery";
            if (StopRule.multipleHeavy(lastLive, d -> d.ownMean, Scheduler.PERIOD)) return "multiple heavy regions";
        }
        return null;
    }

    /**
     * Hooks at the head of MinecraftServer.saveEverything/saveAllChunks, ServerLevel.save and MinecraftServer.reloadResources (Server
     * thread): inside a window held by the STOP, the window becomes a full park first. Every region stopped mid-tick runs to its tick end
     * (the Server thread waits for them, serving chunk steps, as the park does), then the window goes on with every region parked: the save
     * writes no chunk, entity or block entity list half way through a tick, and a reload never changes tags or recipes under a region in
     * the middle of its tick. Not inside a step body (the step may hold a region a stopped region needs to reach its tick end); there the
     * save runs under the STOP, as a save step at a safe point does (counted).
     */
    public static void fullParkNow(String why) {
        Global g = current;
        if (g == null || !THREADS || Thread.currentThread() != g.thread || !g.globalOpen || g.stopped.isEmpty()) return;
        g.upgrade(why);
    }

    /**
     * MinecraftServer.reloadResources returned this future; until it completes (after its apply ran) every window is a full park.
     * Only a reload started off the Server thread is still pending here (on the Server thread vanilla waits for it inside the call).
     */
    public static void reloadStarted(java.util.concurrent.CompletableFuture<?> f) {
        if (f == null || f.isDone() || !THREADS) return;
        RELOADS.incrementAndGet();
        f.whenComplete((v, t) -> RELOADS.decrementAndGet());
    }

    /** Set when an upgrade threw before it held every region; tickFree throws after the window body (a caller may have swallowed it). */
    private boolean upgradeFault;

    private void upgrade(String why) {
        if (gate.inStep()) {
            s2Refused++;
            return;
        }
        long t0 = System.nanoTime();
        // The stopped regions now run to their tick end while the rest of tickServer waits. Their chunk unit asks the
        // mob cap, which runs the spawn-distance tracker's queued updates on the region thread (DistanceManager.hasPlayersNearby ->
        // runAllUpdates), and this window's body already queued some (player moves, teleports: addPlayer/removePlayer). Two region threads,
        // or one and this thread's chunk work in serve() (ServerChunkCache.pollTask -> runDistanceManagerUpdates), then ran the same
        // updates at once and broke its queue (LongLinkedOpenHashSet AIOOBE). So the updates run here first, while every region is still
        // held; during the wait no player tracker change runs (globalOpen is false: PlayerTicketMixin queues them for the window).
        // Every level, also one without a FreeLevel, as before the window's release.
        for (ServerLevel level : server.getAllLevels()) FreeLevel.quietSpawnTracker(level);
        globalOpen = false;
        landOpen = false;
        boolean taken = false;
        boolean was = gate.serverWaits;
        gate.serverWaits = true;
        try {
            gate.stopToPark();
            // The same patience as the window park: a stopped region that is slow but working is waited for, only a
            // wait without progress is a hang, and the original's watchdog does not take the wait for a hung tick. Without the region
            // watchdog the fixed limit, as the park.
            Patience pat = patience;
            if (pat != null) pat.begin(progress(), t0);
            while (!gate.tryTakeAll()) {
                serve();
                throwIfFailed();
                long now = System.nanoTime();
                if (pat == null) {
                    if (now - t0 > STOP_LIMIT_NS) {
                        logRegionThreads();
                        throw new IllegalStateException("[free] regions stopped mid-tick did not reach their tick end for a " + why + " in 60 s: " + gate.waits());
                    }
                } else {
                    if (pat.check(progress(), now) == Patience.Verdict.STALLED) {
                        logRegionThreads();
                        throw new IllegalStateException(String.format(java.util.Locale.ROOT, "[free] regions stopped mid-tick did not reach their tick end for a %s in %.0f s: %s; %s",
                            why, pat.waited(now) / 1e9, pat.capped() ? "still working, but past -Druby.free.parkMaxMs" : String.format(java.util.Locale.ROOT,
                                "no progress for %.0f s (-Druby.free.parkLimitMs)", pat.idle(now) / 1e9), gate.waits()));
                    }
                    if (now - t0 > PARK_NOTE_NS / 2) ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
                }
                LockSupport.parkNanos(this, WAIT_PARK_NS);
            }
            // A stopped region whose tick threw published its failure before its endTick, so the take above can
            // succeed with the failure set (its catch waited for the STOP to go back, Gate.failing): the server ends here, before the rest
            // of this window's body, as the park ends before a window. The window's finally releases every region.
            throwIfFailed();
            taken = true;
        } finally {
            gate.serverWaits = was;
            // Only with every region held. A failure or a hang above throws, and a caller may swallow it
            // (Commands.performCommand for /save-all and /reload): the window then stays closed (the Server thread holds no region now)
            // and tickFree throws right after the window body (upgradeFault).
            if (taken) {
                globalOpen = true;
                landOpen = true;
            } else {
                upgradeFault = true;
            }
        }
        stopped = java.util.Set.of();
        // Player ticket changes queued during the wait (globalOpen was false) run now, before the save
        // or reload, as at the start of a window.
        if (!Lockstep.on()) for (ServerLevel level : server.getAllLevels()) FreeLevel.drainPlayerTickets(level);
        // Every region is held at its tick end now: what windowBegin left behind the stopped regions (their posted tick writes,
        // the land changes queued behind them or during this wait) runs now, in order, as in a full window; later changes of this window
        // then apply at once (FreeLevel.op) without overtaking older ones.
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.afterUpgrade();
        }
        s2Upgrades++;
        s2UpgradeNanos += System.nanoTime() - t0;
        s2ParkWhy.merge("upgraded for " + why, 1L, Long::sum);
    }
    /**
     * Shadow audit (-Druby.report=on only): when the Server thread began to wait for the park of this window (System.nanoTime),
     * 0 outside the wait. Region threads read it inside their tick, before endTick (RegionReport.park).
     */
    volatile long parkAskAt;
    /** Shadow audit, Server thread: the ask of the current (or last) window's park, kept through the window. */
    private long windowAsk;
    /** Server thread, per global tick: why this window may not use the STOP (null: it may), when the STOP was asked (0: not), what it found. */
    private String parkWhy;
    private long stopAsk;
    private List<Region> stoppedList;
    private volatile Throwable failure;
    private volatile String failedIn;
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> stopReasons = new java.util.concurrent.ConcurrentHashMap<>();
    private long parkNanos, longestPark, serveRuns, leafServer;
    /** The park until the last region ended its tick, and after; serve calls in the park, their time and the longest. */
    private long parkRegionsNanos, parkLagNanos, parkServeNanos, longestServe, parkTasks;
    /** Server tasks that still reached the server's own queue after the switch and ran in a window (tellWindow). */
    private long slipped;

    // Counters of the Server thread, summed until the next report.
    private long ticks, stopWaits, stopNanos, windowNanos, regionNanos, chunkNanos, longestTick;
    long savesInline, stepsInline, stepsNested, stepsQueued, stepsPolled, stepsOff, savesQueued, unitRetries, turnsParked;
    /** safety net: Server thread block writes into a region it did not hold while regions ran (checkServerWrite), summed until the next report. */
    long foreignWrites;
    /** fix: tick writes posted to region mailboxes (RegionTicks), from any thread, since the last report. */
    static final java.util.concurrent.atomic.AtomicLong TICK_MAIL = new java.util.concurrent.atomic.AtomicLong();
    private long reportGrants, reportWaits;
    /** Window sub-timers (FreeLevel.eligible: the holder walk and spawn checks; spawnChunks), summed until the next report. */
    long eligibleNanos, spawnChunksNanos;
    /** The window queue's counters at the last report (they are cumulative). */
    private long reportRan, reportLate;
    /** The wait for the park, measured from the last progress; null without the region watchdog. */
    private final Patience patience = RegionWatchdog.ON ? new Patience(PARK_LIMIT_NS, PARK_NOTE_NS, PARK_MAX_NS) : null;
    /** The regions published in the last window (Server thread). */
    private List<RegionData> lastLive = List.of();
    /** Waits for the park that went on past the note period, and the longest one, summed until the next report. */
    private long longParks, longestLongPark;

    private Global(MinecraftServer server) {
        this.server = server;
        this.thread = Thread.currentThread();
        gate = new Gate(steps);
        steps.serverIs(thread);
    }

    /** The gate and steps of this server, shared by all its levels; made on the Server thread by the first level. */
    static Global of(MinecraftServer server) {
        Global g = current;
        if (g == null || g.server != server) {
            current = g = new Global(server);
            LOG.info("[free] global loop: mode {}{}", Free.MODE, THREADS ? " (part 1e: window, steps, region ticks on region threads)" : WINDOW ? " (part 1d: window, steps, region ticks in turn on the Server thread)" : "");
            if (rustcore.cells.Switch.ON) {
                if (rustcore.region.FreeCells.ON) LOG.info("[free] -Druby.cells=on: a busy region cuts its entity phase into cells that idle pool threads help with (rustcore.region.FreeCells)");
                else LOG.warn("[free] -Druby.cells=on: cells need mode free; in mode {} only the census counts (/ruby cells census)", Free.MODE);
            }
        }
        return g;
    }

    public static Global current() {
        return current;
    }

    /** Window sub-timers for the hooks outside this package (a constant: the JIT drops the hook body without -Druby.report=on). */
    public static boolean reportOn() {
        return WindowTimes.ON;
    }

    public static final int MARK_SERVER_PRE = WindowTimes.SERVER_PRE, MARK_FUNCTIONS = WindowTimes.FUNCTIONS, MARK_LEVEL_EVENTS = WindowTimes.LEVEL_EVENTS,
        MARK_LEVEL_TICK = WindowTimes.LEVEL_TICK, MARK_CONNECTIONS = WindowTimes.CONNECTIONS, MARK_PLAYERS = WindowTimes.PLAYERS,
        MARK_CHILDREN_REST = WindowTimes.CHILDREN_REST;

    /** A window sub-timer mark from a tick hook; counts only on the Server thread inside the window. */
    public static void windowMark(int part) {
        WindowTimes.markIfWindow(part);
    }

    /** Pool threads in free mode; 0 when region ticks run in turn on the Server thread. */
    int poolSize() {
        return THREADS && scheduler != null ? scheduler.size : 0;
    }

    /** The verdict of the mod scan for free regions, without waiting. */
    public enum Verdict {
        YES, NO, PENDING,
        /** Integrated (singleplayer) server not opened to LAN yet: nothing changes, and nothing is decided for good (see {@link #lanGate}). */
        LAN
    }

    /** -Druby.free.activateAt=N (tests): free regions start no earlier than server tick N, whatever the verdict; the levels start without. */
    static final int ACTIVATE_AT = Integer.getInteger(rustcore.RubyProperties.key("ruby.free.activateAt"), 0);
    /** The levels of the running server have their regions (made with them, or installed late). */
    private static volatile boolean active;
    /** Why free regions will not start in this run; null while they still may. */
    private static volatile String never;
    /** The server whose first level decided, and what (a later level made before the start follows the first one). */
    private static MinecraftServer madeFor;
    private static Verdict madeAs;
    /**
     * Integrated server only (never set on a dedicated server): true while it waits to be opened to LAN, so {@link #mayStart} is false and
     * every hook runs the original as before this change. Set when its first level is made, cleared when the world was found published.
     */
    private static volatile boolean lanWait;
    /** Integrated server: the server tick at which the world was first seen published, -1 before (Server thread). */
    private static int lanSince = -1;
    /** Integrated server: free regions start this many server ticks after the world was opened to LAN (see {@link #lanGate}). */
    private static final int LAN_SETTLE_TICKS = 20;

    /** Free regions run in the levels (any mode). */
    public static boolean active() {
        return active;
    }

    /**
     * Free regions may still start in this run: no verdict refused them yet (they run already, or the verdict is YES or PENDING). A hook
     * that hands work to a queue decides with this when it queues and with {@link #wrap} (FreeLevel.of) when the work runs: work queued
     * before the late install may run after it, while region threads tick.
     */
    public static boolean mayStart() {
        return never == null && !lanWait;
    }

    /** Free mode runs: region threads tick (or are about to). The hooks only free mode needs check this, not THREADS alone. */
    public static boolean threadsOn() {
        return THREADS && active;
    }

    /**
     * May the current thread change DistanceManager's player trackers (addPlayer/removePlayer, which queue updates
     * of the spawn-distance tracker that region threads run through the mob cap) now? Always outside modded free mode (no region threads,
     * before they start, after they stopped) and in lockstep (unchanged). In modded free mode only on the Server thread inside a window
     * (every region held: parked, or stopped by the STOP); not during the park or STOP wait, an upgrade wait (fullParkNow) or the chunk
     * part, where regions run. PlayerTicketMixin queues the changes elsewhere, and the window runs them.
     */
    public static boolean playerTrackersFree() {
        Global g = current;
        if (g == null || !THREADS || !active || !g.regionsRun || Lockstep.on()) return true;
        return Thread.currentThread() == g.thread && g.globalOpen;
    }

    /** One line for /ruby region status; only reads the state. */
    public static String statusLine() {
        String why = never;
        Global g = current;
        if (active) {
            int pool = g == null ? 0 : g.poolSize();
            return "[ruby] free regions ON (mode " + Free.MODE + (pool > 0 ? ", " + pool + " region threads" : ", in turn on the Server thread") + ")";
        }
        if (why != null) return "[ruby] free regions OFF in this run: " + why;
        if (lanWait) return "[ruby] free regions (mode " + Free.MODE + ") not started: waiting for the world to be opened to LAN";
        return "[ruby] free regions (mode " + Free.MODE + ") not started yet";
    }

    /**
     * The verdict now, never waiting (it used to wait up to 600 s while the first level was made). YES: the static checks 1 to 3 and 5
     * passed and their result fits the files (a fresh scan, or the scan cache after the hashes of the files confirmed it) and, in free mode,
     * start-up check 4 passed; without -Druby.scan=on always YES. PENDING while one of them is not known. NO when one failed, on an
     * integrated server, and ever after in this run (one log line says why): the server stays as with -Druby.regions=off. LAN: an
     * integrated server that is not opened to LAN yet (see {@link #lanGate}); nothing is decided for good.
     */
    public static Verdict verdictNow(MinecraftServer server) {
        if (never != null) return Verdict.NO;
        // A singleplayer (integrated) server pauses only inside IntegratedServer.tickServer; free regions tick on their own clock outside
        // it and would keep running while the game is paused. So an integrated server gets regions only once it is opened to LAN, after
        // which it never pauses (lanGate); a dedicated server goes on with the checks below as before.
        if (!rustcore.Platform.get().dedicatedServer()) {
            Verdict lan = lanGate(server);
            if (lan != null) return lan;
        }
        java.util.List<String> sync = rustcore.region.Hooks.syncProblems();
        if (!sync.isEmpty()) return refuse("a sync hook for Fabric API state did not apply: " + String.join("; ", sync));
        return Verdict.YES;
    }

    /**
     * Integrated (singleplayer) server: LAN until the world is opened to LAN and has run {@link #LAN_SETTLE_TICKS} ticks since, then null (the
     * other checks decide, as on a dedicated server). Vanilla 1.20.1 and 1.21.1: Minecraft.runTick sets its pause flag only while
     * {@code !singleplayerServer.isPublished()}, and IntegratedServer.tickServer pauses (tickPaused, autosave on pause) only on that flag; the
     * published port is never reset (there is no "close LAN"), so a published integrated server ticks as a dedicated one until it stops.
     * The settle ticks: from the moment the world is seen published {@link #mayStart} is true, so the hooks that queue work (light steps, the
     * POI lock) decide as before a start; work they queued before still runs the original way, and is done long before 20 ticks later.
     * The server tick count only moves while the integrated server is not paused, so these are 20 unpaused ticks.
     */
    private static Verdict lanGate(MinecraftServer server) {
        if (server == null || server.isDedicatedServer() || !server.isPublished()) {
            lanWait = true;
            return Verdict.LAN;
        }
        if (lanSince < 0) {
            lanSince = server.getTickCount();
            lanWait = false;
            LOG.info("[free] world opened to LAN at server tick {}: free regions may start in {} ticks", lanSince, LAN_SETTLE_TICKS);
        }
        return server.getTickCount() - lanSince < LAN_SETTLE_TICKS ? Verdict.LAN : null;
    }

    /**
     * Integrated server, the first level of a new server in this JVM (a client opens several worlds one after another; the old server has
     * stopped, Minecraft.disconnect waits for that). The state of this class belongs to one server: a later world starts from scratch,
     * except that free regions do not start again once they ran in this JVM (static state elsewhere was made for one server per run).
     */
    private static void newIntegratedServer() {
        lanSince = -1;
        lanWait = true;
        if (active) {
            active = false;
            current = null;
            refuse("free regions ran in an earlier world of this game session; restart the game to use them again");
        }
    }

    private static synchronized Verdict refuse(String why) {
        if (never == null) {
            never = why;
            LOG.warn("[free] Free regions could not be enabled; staying in {} single-threaded mode. Reason: {}",
                rustcore.Platform.get().name().equals("fabric") ? "Fabric" : "Forge", why);
        }
        return Verdict.NO;
    }

    /**
     * ServerLevelMixin, at the end of a level's constructor (Server thread). YES: it gets its regions now (the old path, with the verdict
     * known already, for example on the confirmed scan cache in the turn and window modes); PENDING: it starts without, with the passthrough
     * random and neighbour updater, and gets them in {@link #activateIfReady}; NO: nothing. The first level of a server decides for all
     * levels made before free regions start, so the levels never differ; a level made after the start gets its regions at once.
     */
    public static synchronized Verdict atLevelMade(ServerLevel level) {
        MinecraftServer s = level.getServer();
        if (madeFor != s && !rustcore.Platform.get().dedicatedServer()) newIntegratedServer();
        if (active) return Verdict.YES;
        if (madeFor == s) return madeAs == Verdict.YES ? Verdict.YES : never != null ? Verdict.NO : madeAs == Verdict.LAN ? Verdict.LAN : Verdict.PENDING;
        madeFor = s;
        Lockstep.decide(s);
        Verdict v = verdictNow(s);
        if (v == Verdict.YES && ACTIVATE_AT > 0) v = Verdict.PENDING;
        madeAs = v;
        madeAt = System.nanoTime();
        if (v == Verdict.YES) LOG.info("[free] {}: the verdict is known, the levels get regions as they are made", level.dimension().location());
        else if (v == Verdict.PENDING) LOG.info("[free] the levels start without regions; free regions start between two ticks once the mod scan{} passes{}",
            THREADS ? " and start-up check 4" : "", ACTIVATE_AT > 0 ? ", not before tick " + ACTIVATE_AT + " (-Druby.free.activateAt)" : "");
        else if (v == Verdict.LAN) LOG.info("[free] singleplayer world: no free regions until it is opened to LAN");
        return v;
    }

    /** After a level got its regions at construction: what belongs to the whole server (once). */
    public static void installedAtMade(ServerLevel level) {
        if (THREADS) ((SafeSequences) level.getRandomSequences()).rustcore$makeSafe();
        if (!active) {
            if (THREADS) safeShapes();
            active = true;
        }
    }

    /** The fluid shape caches (FluidShapeMixin): a cache that cannot be copied now stays and is used under the LEAF lock. */
    private static void safeShapes() {
        for (net.minecraft.world.level.material.Fluid f : net.minecraft.core.registries.BuiltInRegistries.FLUID) {
            if (!(f instanceof SafeShapes s)) continue;
            try {
                s.rustcore$makeSafe();
            } catch (RuntimeException e) {
                LOG.warn("[free] fluid shape cache of {} not swapped ({}); it is used under the LEAF lock", f, e.toString());
            }
        }
    }

    /**
     * Head of every server tick (ServerLoopMixin, also for mode turn and for a mod's own server loop), on the Server thread, between two
     * ticks: once the verdict is YES (and not before -Druby.free.activateAt), every level gets its regions now (LateStart). Each level
     * is first built and read without changing anything; an exception there leaves every level as it is and free regions do not start in
     * this run. Then the fields are written and the contents moved; an exception from there on is a crash report (the levels would be half
     * free). The rest of this tick already runs with regions.
     */
    public static void activateIfReady(MinecraftServer server) {
        if (active || restored || !Free.ON || !("turn".equals(Free.MODE) || WINDOW)) return;
        if (Thread.currentThread() != server.getRunningThread()) return;
        Lockstep.decide(server);
        Verdict v = never != null ? Verdict.NO : server.getTickCount() < ACTIVATE_AT ? Verdict.PENDING : verdictNow(server);
        if (v == Verdict.NO) {
            // For good: the levels that got the passthrough random and neighbour updater get their originals back.
            for (ServerLevel level : server.getAllLevels()) FreeLevel.noPassthrough(level);
            restored = true;
            return;
        }
        if (v == Verdict.PENDING || v == Verdict.LAN) return;
        activate(server);
    }

    private static void activate(MinecraftServer server) {
        long t0 = System.nanoTime();
        List<LateStart> plans = new java.util.ArrayList<>();
        try {
            for (ServerLevel level : server.getAllLevels()) {
                if (level.isDebug() || FreeLevel.of(level) != null) continue;
                plans.add(new LateStart(level));
            }
        } catch (Throwable e) {
            current = null;
            LOG.error("[free] free regions could not be installed into the running levels; nothing was changed", e);
            refuse("the late install failed before any level was changed: " + e);
            for (ServerLevel level : server.getAllLevels()) FreeLevel.noPassthrough(level);
            restored = true;
            return;
        }
        long t1 = System.nanoTime();
        try {
            for (LateStart p : plans) p.apply();
            if (THREADS) {
                java.util.Set<Object> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                for (ServerLevel level : server.getAllLevels()) if (seen.add(level.getRandomSequences())) ((SafeSequences) level.getRandomSequences()).rustcore$makeSafe();
                safeShapes();
            }
            active = true;
        } catch (Throwable e) {
            throw new net.minecraft.ReportedException(net.minecraft.CrashReport.forThrowable(e, "ruby: installing free regions into the running levels"));
        }
        long t2 = System.nanoTime();
        if (!rustcore.Platform.get().dedicatedServer()) LOG.info("[free] world opened to LAN: free regions start");
        StringBuilder b = new StringBuilder();
        for (LateStart p : plans) b.append("; ").append(p.counts());
        LOG.info(String.format(java.util.Locale.ROOT, "[free] free regions started at server tick %d (%.1f s after the levels were made)%s, in %.1f ms (read %.1f, install %.1f)%s",
            server.getTickCount(), madeAt == 0 ? 0.0 : (t2 - madeAt) / 1e9, ACTIVATE_AT > 0 ? " (-Druby.free.activateAt=" + ACTIVATE_AT + ")" : "",
            (t2 - t0) / 1e6, (t1 - t0) / 1e6, (t2 - t1) / 1e6, b));
    }

    /** Free regions will not start, and the levels have their original objects back. */
    private static volatile boolean restored;
    /** When the first level was made without regions, for the log. */
    private static long madeAt;

    // The loop.

    /** Before the park timeout ends the server, where each region thread is (its region and stack), so a hang shows its place. */
    private static void logRegionThreads() {
        for (java.util.Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            if (!(e.getKey() instanceof RegionThread)) continue;
            StringBuilder b = new StringBuilder("[free] park timeout: ").append(e.getKey().getName()).append(" (").append(e.getKey().getState()).append(')');
            for (StackTraceElement el : e.getValue()) b.append("\n\tat ").append(el);
            LOG.error(b.toString());
        }
    }

    /** Instead of tickServer in runServer. */
    public void tick(MinecraftServer server, BooleanSupplier haveTime) {
        if (THREADS) {
            tickFree(server, haveTime);
            return;
        }
        long t0 = System.nanoTime();
        gate.wantStop();
        gate.serverWaits = true; // every gate change wakes this loop (Gate.wakeAll)
        try {
            while (!gate.tryStop()) {
                stopWaits++;
                stepsPolled += steps.poll(gate, null);
                if (System.nanoTime() - t0 > STOP_LIMIT_NS) throw new IllegalStateException("[free] STOP not granted in 60 s: " + gate.waits());
                LockSupport.parkNanos(this, 100_000L);
            }
        } finally {
            gate.serverWaits = false;
        }
        long t1 = System.nanoTime();
        try {
            queue.run(server, 5_000_000L, false);
            server.tickServer(haveTime);
        } finally {
            gate.releaseServer();
        }
        long t2 = System.nanoTime();
        ProfilerFiller p = server.getProfiler();
        p.push("rustcore-regions");
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.windowPhase(this);
        }
        long t3 = System.nanoTime();
        p.popPush("rustcore-chunks");
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.chunkPart(haveTime);
        }
        stepsPolled += steps.poll(gate, turn);
        p.pop();
        long t4 = System.nanoTime();
        // tickServer measured only the window; the tick time (/forge tps, the 0.2 average) also counts regions and chunks.
        ((ServerTimes) server).rustcore$addTickTime(t4 - t2);
        ticks++;
        // The tick completed: keep the original's next-tick time at most KEEP_BEHIND_MS behind, so steady slow ticks never add up to the
        // 60 s ServerWatchdog limit (a tick that never ends still trips it). "Can't keep up" still prints.
        ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
        stopNanos += t1 - t0;
        windowNanos += t2 - t1;
        regionNanos += t3 - t2;
        chunkNanos += t4 - t3;
        longestTick = Math.max(longestTick, t4 - t0);
        if (Free.REPORT > 0 && server.getTickCount() % Free.REPORT == 0) report();
        RegionReport.window(server);
    }

    // Free mode.

    /**
     * One global tick of free mode. In lockstep, tickLevel releases and rejoins a batch
     * inside each level tick. Otherwise region ticks run on the pool all the time; this thread only asks them to park at the end of their tick
     * for the window (those behind schedule first), runs the window with all of them held, and then the chunk part without them.
     */
    private void tickFree(MinecraftServer server, BooleanSupplier haveTime) {
        if (scheduler == null) {
            // Start-up check 4 ran on the pure levels (only the mod side). It runs again now, with FreeLevel installed and no region
            // thread started yet. A contained add in lockstep is flushed at the level barrier.
            // Tasks for the server go to the window queue from now on; those that came in before (packets of players online before the
            // late start, server.execute) run here once, before any region thread starts, as the original would run them now.
            looping = true;
            int old = WindowQueue.drainServer(server);
            if (old > 0) LOG.info("[free] part 1e: {} tasks queued for the server before the start ran first", old);
            scheduler = new Scheduler(this, POOL);
            regionsRun = true;
            LOG.info("[free] part 1e: {} region threads; window queue {} ms", POOL, QUEUE_BUDGET_NS / 1_000_000L);
            Isolate.announce();
        }
        throwIfFailed();
        long t0 = System.nanoTime();
        // Every gate change unparks this thread while it waits here (Gate.serverWaits); the park is only the fallback for a missed wake.
        gate.serverWaits = true;
        try {
            if (scheduler.lockstep && !Lockstep.on()) {
                while (!scheduler.lockstepDone()) {
                    serve();
                    throwIfFailed();
                    if (System.nanoTime() - t0 > STOP_LIMIT_NS) {
                        logRegionThreads();
                        throw new IllegalStateException("[free] lockstep: regions did not tick in 60 s");
                    }
                    // Test only, kept short: Scheduler.done clears a region's lockstep tick after its endTick woke this thread.
                    LockSupport.parkNanos(this, 50_000L);
                }
            }
            boolean all = false;
            Patience pat = patience;
            if (pat != null) pat.begin(progress(), t0);
            boolean noted = false;
            gate.lastParkAt = 0;
            if (RegionReport.ON && !Lockstep.on()) parkAskAt = t0;
            // After the grace, a STOP at safe points instead of the wait for every tick end (when allowed this tick and by the budget).
            parkWhy = Lockstep.on() ? "lockstep" : parkOnly();
            stopAsk = 0;
            stoppedList = null;
            throttledNow = false;
            declinedNow = false;
            try {
            while (true) {
                if (stopAsk == 0) {
                    if (!all) all = gate.windowPark(false);
                    if (all && gate.tryTakeAll()) break;
                    if (parkWhy == null) {
                        long now = System.nanoTime();
                        if (now - t0 >= GRACE_NS) {
                            if (STOP_RULE && !stopHelps(now)) {
                                // Recheck as peers finish or the last running tick overruns.
                                if (!declinedNow) {
                                    declinedNow = true;
                                    s2Declined++;
                                }
                            } else if (budget.allows(now)) {
                                // Every region is asked to park (none begins a new tick) and to stop at its next safe point.
                                gate.windowPark(true);
                                all = true;
                                gate.wantWindowStop();
                                stopAsk = now;
                            } else if (!throttledNow) {
                                throttledNow = true;
                                budget.throttled++;
                            }
                        }
                    }
                }
                if (stopAsk != 0 && (stoppedList = gate.tryStopWindow()) != null) break;
                stopWaits++;
                long s0 = System.nanoTime();
                boolean taken;
                if (stopAsk != 0) {
                    taken = serveInStop();
                } else if (PARK_SERVE_ONE) {
                    taken = serveInPark(all);
                    if (!all) all = gate.windowPark(false);
                } else {
                    serve();
                    taken = false;
                }
                long sd = System.nanoTime() - s0;
                parkServeNanos += sd;
                longestServe = Math.max(longestServe, sd);
                if (taken) break;
                throwIfFailed();
                long now = System.nanoTime();
                if (pat == null) {
                    if (now - t0 > STOP_LIMIT_NS) {
                        logRegionThreads();
                        throw new IllegalStateException("[free] regions did not park in 60 s: " + gate.waits());
                    }
                } else {
                    // A region that is slow but working (25k items in one tick) is waited for; only a wait without progress is a
                    // hang. The stacks of every region thread go to the log first, as before.
                    Patience.Verdict v = pat.check(progress(), now);
                    if (v == Patience.Verdict.STALLED) {
                        logRegionThreads();
                        throw new IllegalStateException(String.format(java.util.Locale.ROOT, "[free] regions did not park in %.0f s: %s; %s",
                            pat.waited(now) / 1e9, pat.capped() ? "still working, but past -Druby.free.parkMaxMs" : String.format(java.util.Locale.ROOT,
                                "no progress for %.0f s (-Druby.free.parkLimitMs)", pat.idle(now) / 1e9), gate.waits()));
                    }
                    // While they work, the original's watchdog must not take the wait for a hung tick.
                    if (now - t0 > PARK_NOTE_NS / 2) ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
                    if (v == Patience.Verdict.NOTE) {
                        noted = true;
                        long idleMs = pat.idle(now) / 1_000_000L;
                        String how = idleMs * 1_000_000L < PARK_NOTE_NS / 2 ? "still working" : String.format(java.util.Locale.ROOT,
                            "no progress for %d s (a hang after %d s without progress)", idleMs / 1000, PARK_LIMIT_NS / 1_000_000_000L);
                        LOG.warn("[free] regions have not parked for {} s, {} ({} steps in this wait, last progress {} ms ago); the server waits for them: {}{}",
                            String.format(java.util.Locale.ROOT, "%.0f", pat.waited(now) / 1e9), how, pat.changes(), idleMs, gate.waits(),
                            RegionWatchdog.running(scheduler, now));
                    }
                }
                LockSupport.parkNanos(this, WAIT_PARK_NS);
            }
            } finally {
                // A STOP asked and not taken (a throw while waiting) is withdrawn, or every region would stay held at its safe point.
                if (stopAsk != 0 && stoppedList == null) gate.cancelWindowStop();
            }
            // a region that failed may have parked last, so the take succeeded (taken, or tryTakeAll above) with the failure
            // already set: no window then, the server ends with it.
            if (failure != null) {
                gate.releaseWindow();
                throwIfFailed();
            }
            if (noted) {
                long took = System.nanoTime() - t0;
                longParks++;
                longestLongPark = Math.max(longestLongPark, took);
                LOG.warn("[free] the regions parked after {} s; the server goes on", String.format(java.util.Locale.ROOT, "%.1f", took / 1e9));
            }
        } finally {
            gate.serverWaits = false;
        }
        long t1 = System.nanoTime();
        if (RegionReport.ON && !Lockstep.on()) {
            parkAskAt = 0;
            windowAsk = t0;
            WindowTimes.park(t0, t1, gate.lastParkAt, lastLive);
            WindowTimes.begin(t1);
        }
        // The park split into the time until the last region ended its tick and the time after, when all regions
        // waited for this thread (a serve call that was still running, or the park's sleep).
        long lp = gate.lastParkAt;
        long regionsDone = lp > t0 ? Math.min(lp, t1) : t0;
        parkRegionsNanos += regionsDone - t0;
        parkLagNanos += t1 - regionsDone;
        // Which regions are stopped mid-tick in this window (none after a full park, or when the STOP found every region parked).
        int midTick = stoppedList == null ? 0 : stoppedList.size();
        stopped = midTick == 0 ? java.util.Set.of() : java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        if (midTick > 0) stopped.addAll(stoppedList);
        if (midTick == 0) fullParkWhy = null; // every region was parked: this window applies what a pins change asked for
        stage2Count(t0, t1, midTick);
        List<Region> owed = List.of();
        globalOpen = true;
        landOpen = true;
        try {
            // ISOLATE: regions frozen since the last window (crash report, disconnects, save, fresh thread), players in frozen land.
            // With regions stopped mid-tick only the disconnects (a pending freeze made this a full park; one that came after waits).
            if (Isolate.ON) {
                if (stopWindow()) Isolate.windowStopped(this);
                else Isolate.window(this);
            }
            if (WindowTimes.ON) WindowTimes.mark(WindowTimes.ISOLATE);
            for (ServerLevel level : server.getAllLevels()) {
                FreeLevel fl = FreeLevel.of(level);
                if (fl != null) fl.windowBegin();
                else FreeLevel.drainPlayerTickets(level); // PlayerTicketMixin queues for every level
            }
            // Tasks that reached the server's own queue after the switch (a thread that read looping as false late): they never run
            // outside the window (pollWindow), and run here first, in order. Such a task can still arrive while the window runs, after a
            // later task of its thread went to the window queue, so queue.run and runNext take the server's queue again before each
            // window task (WindowQueue.run).
            slipped += WindowQueue.drainServer(server);
            if (!Lockstep.on()) {
                LandWait.queue(true);
                try {
                    queue.run(server, QUEUE_BUDGET_NS, true);
                } finally {
                    LandWait.queue(false);
                }
            } else {
                round.begin();
                lastLive = new java.util.ArrayList<>();
            }
            if (WindowTimes.ON) WindowTimes.mark(WindowTimes.QUEUE);
            server.tickServer(haveTime);
            AutosaveSpread.end();
            if (stopped.isEmpty()) AutosaveSpread.data(server);
            if (upgradeFault) {
                // A full park for a save or reload threw (a region failed or hung) and a caller swallowed it.
                upgradeFault = false;
                throwIfFailed();
                throw new IllegalStateException("[free] regions stopped mid-tick did not reach their tick end for a save or reload in this window");
            }
            if (WindowTimes.ON) WindowTimes.mark(WindowTimes.SERVER_POST);
            if (Lockstep.on()) {
                // Includes server-side commands after a level has already ticked.
                finishTransfers();
                RegionReport.window(server);
            } else {
                List<RegionData> live = new java.util.ArrayList<>();
                for (ServerLevel level : server.getAllLevels()) {
                    FreeLevel fl = FreeLevel.of(level);
                    if (fl == null) continue;
                    fl.windowEnd();
                    collect(fl, live);
                }
                // The report's own work (its 30 s log lines) is its own window part, not collect+publish.
                if (WindowTimes.ON) WindowTimes.mark(WindowTimes.PUBLISH);
                RegionReport.window(server);
                if (WindowTimes.ON) WindowTimes.mark(WindowTimes.REPORT);
                lastLive = live;
                scheduler.publish(live);
                if (WindowTimes.ON) WindowTimes.mark(WindowTimes.PUBLISH);
                owed = owedParks();
                // The spawn-distance trackers of every level are quiet as the very last step before the release
                // (FreeLevel.quietSpawnTracker), whatever ran after a level's own windowEnd (other levels' windowEnd, the report, publish,
                // owedParks) and for levels without a FreeLevel. One queue test per level when nothing is queued.
                for (ServerLevel level : server.getAllLevels()) FreeLevel.quietSpawnTracker(level);
            }
        } finally {
            AutosaveSpread.end();
            if (WindowTimes.ON) WindowTimes.end(System.nanoTime());
            globalOpen = false;
            landOpen = false;
            stopped = java.util.Set.of();
            gate.releaseWindow(owed);
            long released = System.nanoTime();
            if (stopAsk != 0) {
                // A STOP that was upgraded to a full park still stopped its regions until the upgrade (counted at its cost to them).
                budget.stopped(stopAsk, released, midTick);
                if (RegionReport.ON) s2WindowNanos += released - t1;
            }
            if (STOP_RULE && STOP_WINDOW) stopRule.record(released - t1, midTick > 0);
            scheduler.windowEnded(released);
            scheduler.wake();
        }
        long t2 = System.nanoTime();
        ProfilerFiller p = server.getProfiler();
        p.push("rustcore-chunks");
        // Queued steps are tried again only after the chunk part (the park, waitUntilNextTick and the chunk executor's pollTask
        // serve them at once otherwise), so the gate refuses item yields while a step holds the region back until then (Gate.stepsDeferred).
        gate.stepsDeferred(true);
        try {
            for (ServerLevel level : server.getAllLevels()) {
                FreeLevel fl = FreeLevel.of(level);
                if (fl != null && !Lockstep.on()) fl.chunkPartFree(haveTime);
            }
        } finally {
            gate.stepsDeferred(false);
        }
        stepsPolled += steps.poll(gate, null);
        p.pop();
        leafServer += Threads.leafReleaseServer();
        long t3 = System.nanoTime();
        // tickServer measured only the window; the tick time (/forge tps, the 0.2 average) also counts the chunk part. Region ticks run
        // on their own threads and are reported per region.
        ((ServerTimes) server).rustcore$addTickTime(t3 - t2);
        ticks++;
        // The tick completed: keep the original's next-tick time at most KEEP_BEHIND_MS behind, so steady slow ticks never add up to the
        // 60 s ServerWatchdog limit (a tick that never ends still trips it). "Can't keep up" still prints.
        ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
        stopNanos += t1 - t0;
        parkNanos += t1 - t0;
        longestPark = Math.max(longestPark, t1 - t0);
        windowNanos += t2 - t1;
        chunkNanos += t3 - t2;
        longestTick = Math.max(longestTick, t3 - t0);
        if (Free.REPORT > 0 && server.getTickCount() % Free.REPORT == 0) report();
    }

    /**
     * In a full window, for a task that only waits (LandWait): closes the window, so the regions tick on, until the task is ready, then
     * takes every region again. Chunk work goes on here as it does between two windows.
     */
    void pause(BooleanSupplier ready, long limitNanos) {
        List<RegionData> live = new java.util.ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl == null) continue;
            fl.windowEnd();
            fl.random.takeOver();
            List<Region> rs = fl.land.regions();
            fl.random.sole = rs.size() == 1;
            for (Region r : rs) {
                RegionData d = (RegionData) r.game;
                // The seed of this tick is taken (collect, at the last window's end or at the end of this one).
                d.random.setSeed(RandomState.regionSeed(fl.random.levelSeed() ^ ++LandWait.count * 0x9E3779B97F4A7C15L, server.getTickCount(), r.id));
                d.upkeepAt = System.nanoTime();
                live.add(d);
            }
        }
        lastLive = live;
        scheduler.publish(live);
        for (ServerLevel level : server.getAllLevels()) FreeLevel.quietSpawnTracker(level);
        long t0 = System.nanoTime();
        if (WindowTimes.ON) WindowTimes.end(t0);
        globalOpen = false;
        landOpen = false;
        gate.releaseWindow(List.of());
        scheduler.windowEnded(t0);
        scheduler.wake();
        gate.serverWaits = true;
        try {
            while (!ready.getAsBoolean() && System.nanoTime() - t0 < limitNanos) {
                stepsPolled += steps.poll(gate, null);
                boolean any = false;
                for (ServerLevel level : server.getAllLevels()) if (level.getChunkSource().pollTask()) {
                    serveRuns++;
                    any = true;
                }
                throwIfFailed();
                if (!any) LockSupport.parkNanos(this, 100_000L);
            }
        } finally {
            // Whatever happened, the caller goes on inside the window.
            long p0 = System.nanoTime();
            gate.windowPark(true);
            while (!gate.tryTakeAll()) {
                if (serveInPark(true)) break;
                if (System.nanoTime() - p0 > STOP_LIMIT_NS) {
                    logRegionThreads();
                    throw new IllegalStateException("[free] regions did not park in 60 s after a wait for land: " + gate.waits());
                }
                LockSupport.parkNanos(this, WAIT_PARK_NS);
            }
            gate.serverWaits = false;
            globalOpen = true;
            landOpen = true;
            ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
            if (WindowTimes.ON) WindowTimes.begin(System.nanoTime());
        }
        throwIfFailed();
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.windowBegin();
            else FreeLevel.drainPlayerTickets(level);
        }
    }

    final TickRound round = new TickRound();
    private boolean inBatch;

    private void collect(FreeLevel fl, List<RegionData> live) {
        List<Region> rs = fl.land.regions();
        fl.random.takeOver();
        fl.random.sole = rs.size() == 1;
        long seed = fl.random.levelSeed();
        int tick = server.getTickCount();
        long now = System.nanoTime();
        for (Region r : rs) {
            RegionData d = (RegionData) r.game;
            // A region stopped mid-tick keeps drawing the numbers it was seeded with at its last upkeep (reseeding it half way
            // through a tick would change what the rest of that tick draws); it is reseeded at its next parked window.
            if (parked(r)) {
                d.random.setSeed(RandomState.regionSeed(seed, tick, r.id));
                d.upkeepAt = now;
            }
            live.add(d);
        }
    }

    /**
     * End of a window held by the STOP: the regions stopped mid-tick that must join the next window parked (they stay asked to park
     * after the release, end their current tick and wait at its end): those that keep queued land changes back (FreeLevel.landBlockers),
     * and those without upkeep for longer than -Druby.free.owedParkMs.
     */
    private List<Region> owedParks() {
        if (!stopWindow()) return List.of();
        java.util.Set<Region> blockers = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        int deferred = 0;
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl == null) continue;
            blockers.addAll(fl.landBlockers());
            deferred += fl.landPending();
        }
        long now = System.nanoTime();
        List<Region> owed = new java.util.ArrayList<>();
        for (Region r : stopped) {
            if (r.retired() || !(r.game instanceof RegionData d)) continue;
            if (blockers.contains(r) || now - d.upkeepAt > OWED_NS) owed.add(r);
        }
        s2Owed += owed.size();
        s2Deferred += deferred;
        s2DeferredMax = Math.max(s2DeferredMax, deferred);
        return owed;
    }

    /** Volatile timing hints only. Gate still checks ownership and failures under its lock. */
    private boolean stopHelps(long now) {
        boolean found = false;
        for (RegionData d : lastLive) {
            long began = d.tickBegan;
            if (began == 0) continue;
            if (found || !stopRule.straggler(d.ownMean, began, now, Scheduler.PERIOD)) return false;
            found = true;
        }
        return found;
    }

    /** Window STOP report: which path this window took. */
    private void stage2Count(long t0, long t1, int midTick) {
        if (!RegionReport.ON || Lockstep.on()) return;
        if (stoppedList != null) {
            s2Stop++;
            if (midTick == 0) s2StopEmpty++;
            long lat = t1 - stopAsk;
            s2StopLatency += lat;
            s2StopLatencyMax = Math.max(s2StopLatencyMax, lat);
            s2Mid += midTick;
            s2MidMax = Math.max(s2MidMax, midTick);
        } else if (t1 - t0 < GRACE_NS) {
            s2Grace++;
        } else {
            s2Full++;
            s2ParkWhy.merge(parkWhy != null ? parkWhy : throttledNow ? "budget" : declinedNow ? "no isolated straggler" : "quick park", 1L, Long::sum);
        }
    }

    /** Window STOP report line (RegionReport.window, every 30 s with -Druby.report=on); resets. */
    String stage2Report() {
        long now = System.nanoTime();
        double secs = Math.max(1e-9, (now - s2Since) / 1e9);
        long windows = s2Grace + s2Full + s2Stop;
        long st = Math.max(1, s2Stop);
        StringBuilder b = new StringBuilder(String.format(java.util.Locale.ROOT,
            "[report] Stage 2 window (-Druby.free.window=%s, grace %d ms, budget %.0f%%, owed park %d ms): %d windows over %.0f s = %.1f Hz global tick; "
                + "full park within the grace %d, full park after it %d, STOP %d (%d found every region parked); STOP latency mean %.2f ms, max %.1f ms; "
                + "regions stopped mid-tick per STOP window %.2f (max %d); STOP window length mean %.2f ms; upgraded to a full park %d (%.1f ms; in a step, not upgraded, %d); "
                + "owed parks %d; land changes left queued after STOP windows %d (max %d); STOP skipped for the budget %d (gap now %.1f ms, cost %.2f ms); "
                + "STOP not needed (no isolated straggler, StopRule%s) %d; full park reasons:",
            STOP_WINDOW ? "stop" : "park", GRACE_NS / 1_000_000L, STOP_SHARE * 100, OWED_NS / 1_000_000L, windows, secs, windows / secs,
            s2Grace, s2Full, s2Stop, s2StopEmpty, s2StopLatency / 1e6 / st, s2StopLatencyMax / 1e6, s2Mid / (double) st, s2MidMax,
            s2WindowNanos / 1e6 / st, s2Upgrades, s2UpgradeNanos / 1e6, s2Refused, s2Owed, s2Deferred, s2DeferredMax, budget.throttled,
            budget.gap() == Long.MAX_VALUE ? -1.0 : budget.gap() / 1e6, budget.cost() / 1e6, STOP_RULE ? "" : " off", s2Declined));
        if (s2ParkWhy.isEmpty()) b.append(" none");
        s2ParkWhy.forEach((k, v) -> b.append(' ').append(k).append('=').append(v));
        s2Grace = s2Full = s2Stop = s2StopEmpty = s2Upgrades = s2UpgradeNanos = s2Refused = s2StopLatency = s2StopLatencyMax = s2Mid = s2MidMax = 0;
        s2Owed = s2Deferred = s2DeferredMax = s2WindowNanos = s2Declined = 0;
        budget.throttled = 0;
        s2ParkWhy.clear();
        s2Since = now;
        return b.toString();
    }

    /** Called inside ServerLevel.tick, so the server's own level iterator orders the batches. */
    void tickLevel(FreeLevel fl) {
        fl.windowEnd();
        List<RegionData> batch = new java.util.ArrayList<>();
        collect(fl, batch);
        lastLive.addAll(batch);
        int serial = round.nextLevel();
        for (RegionData d : batch) {
            d.serial = serial;
            // A cross-region schedule must see the destination clock already at this tick.
            if (!d.region.frozen()) fl.advanceClock(d, !fl.runsNormally());
        }
        inBatch = true;
        scheduler.publish(batch);
        leafServer += Threads.leafReleaseServer();
        globalOpen = false;
        landOpen = false;
        gate.releaseWindow();
        long start = System.nanoTime();
        scheduler.windowEnded(start);
        scheduler.wake();
        gate.serverWaits = true;
        try {
            // Never request parking before all permits are spent. A worker may be
            // waiting for a server chunk step even while it holds a dimension STOP.
            round.awaitLevel(gate, scheduler::lockstepDone, () -> {
                // Vanilla normally polls chunk sources between ticks. Speculative polls here
                // can promote a reloaded chunk partway through the entity walk. Help explicit
                // waiters immediately; keep a one-tick backstop for untracked mod futures.
                // Only in lockstep (Carpet): modded servers keep serving chunk work at every wait (speed first).
                if (!Lockstep.on() || gate.hasChunkWaiter() || System.nanoTime() - start >= 50_000_000L) serve();
                throwIfFailed();
                if (System.nanoTime() - start > STOP_LIMIT_NS) {
                    logRegionThreads();
                    throw new IllegalStateException("[free] Level tick timed out for " + fl.level.dimension().location());
                }
                LockSupport.parkNanos(this, 50_000L);
            });
            globalOpen = true;
            landOpen = true;
            inBatch = false;
            throwIfFailed();
            // Apply queued ownership changes before callbacks can load more land.
            finishTransfers();
            round.finishLevel();
            finishTransfers();
        } finally {
            gate.serverWaits = false;
            inBatch = false;
        }
    }

    private void finishTransfers() {
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel target = FreeLevel.of(level);
            if (target != null) target.finishTransfers();
        }
    }

    // Gate waits of the region threads by kind since the last report, and the Server thread's chunk steps.
    private final long[] repWait = new long[Gate.Kind.values().length], repWaitServer = new long[Gate.Kind.values().length];
    private long repStepRuns, repStepNanos, repWaitAt;
    private final long[] repOwn = new long[5];
    private long repLanes, repOverlaps, repSLT, repSLW, repSLN, repSLP, repShortRel, repShortYield;
    private long repCreateLanes, repCreateCalls, repCreateOverlaps;
    private final java.util.Map<String, Long> repLaneWait = new java.util.HashMap<>();

    private final java.util.Map<String, Long> repModLane = new java.util.HashMap<>();
    private long repScoped;

    /**
     * The waits of every mod lane (scan check 5) since the last report, from the lane wait counts,
     * and the five longest; the whole time since start too, so a slow lane shows even in a quiet window.
     */
    private String modLaneWaits() {
        java.util.Set<String> names = ModLanes.NAMES;
        if (names.isEmpty()) return "";
        java.util.List<long[]> rows = new java.util.ArrayList<>();
        java.util.List<String> keys = new java.util.ArrayList<>();
        long sum = 0;
        for (String n : names) {
            java.util.concurrent.atomic.AtomicLong w = gate.laneWaitNs.get(n);
            long cur = w == null ? 0 : w.get(), d = cur - repModLane.getOrDefault(n, 0L);
            repModLane.put(n, cur);
            sum += d;
            keys.add(n.startsWith("lane ") ? n.substring(5) : n);
            rows.add(new long[] {d, cur, keys.size() - 1});
        }
        rows.sort((x, y) -> x[0] != y[0] ? Long.compare(y[0], x[0]) : Long.compare(y[1], x[1]));
        StringBuilder b = new StringBuilder(String.format(java.util.Locale.ROOT, "; mod lane waits %.0f ms over %d lanes (scoped give-backs %d), top 5:",
            sum / 1e6, names.size(), gate.scopedReleases - repScoped));
        repScoped = gate.scopedReleases;
        for (int i = 0; i < Math.min(5, rows.size()); i++) {
            long[] r = rows.get(i);
            b.append(String.format(java.util.Locale.ROOT, " %s=%.0fms(total %.0fms)", keys.get((int) r[2]), r[0] / 1e6, r[1] / 1e6));
        }
        return b.toString();
    }

    private void waitReport() {
        long[] w = new long[repWait.length], ws = new long[repWait.length];
        for (RegionThread t : scheduler.threads) {
            Ctx c = t.ctx;
            for (int i = 0; i < w.length; i++) {
                w[i] += c.waitNs[i];
                ws[i] += c.waitServerNs[i];
            }
        }
        long now = System.nanoTime();
        double secs = repWaitAt == 0 ? 0 : (now - repWaitAt) / 1e9;
        StringBuilder b = new StringBuilder();
        for (Gate.Kind k : Gate.Kind.values()) {
            int i = k.ordinal();
            long d = w[i] - repWait[i], ds = Math.min(Math.max(0, ws[i] - repWaitServer[i]), Math.max(0, d));
            repWait[i] = w[i];
            repWaitServer[i] = ws[i];
            if (d <= 0) continue;
            b.append(String.format(java.util.Locale.ROOT, " %s %.0f ms (%.0f while the Server thread held a region)", k, d / 1e6, ds / 1e6));
        }
        long[] ow = new long[5];
        for (RegionThread t : scheduler.threads) for (int i = 0; i < 5; i++) ow[i] += t.ctx.ownWhyNs[i];
        b.append(String.format(java.util.Locale.ROOT, "; OWN by cause: stop wanted %.0f ms, step wants region %.0f, enter wants %.0f, held by another %.0f, other %.0f",
            // the counters are read while the regions run (a diagnostic, not a snapshot); a negative difference shows as 0
            Math.max(0, ow[0] - repOwn[0]) / 1e6, Math.max(0, ow[1] - repOwn[1]) / 1e6, Math.max(0, ow[2] - repOwn[2]) / 1e6, Math.max(0, ow[3] - repOwn[3]) / 1e6, Math.max(0, ow[4] - repOwn[4]) / 1e6));
        System.arraycopy(ow, 0, repOwn, 0, 5);
        long sl = Threads.savedDataLanes.get(), so = Threads.savedDataServerOverlaps.get();
        b.append(String.format(java.util.Locale.ROOT, "; saved data reads on a lane %d (lane %s), Server thread reads outside a step while a region held the lane %d; Server thread lanes in steps %d (waited %d times, %.0f ms; passed a waiting holder %d)",
            sl - repLanes, Threads.SAVED_DATA_LANE ? "on" : "off", so - repOverlaps, gate.serverLaneTakes - repSLT, gate.serverLaneWaits - repSLW,
            (gate.serverLaneWaitNanos - repSLN) / 1e6, gate.serverLanePassed - repSLP));
        long cl = Threads.createRailwayLanes.get(), cc = Threads.createRailwayCalls.get(), co = Threads.createRailwayServerOverlaps.get();
        b.append(String.format(java.util.Locale.ROOT, "; create railway lane %d (calls %d, lane %s, overlaps %d)",
            cl - repCreateLanes, cc - repCreateCalls, Threads.CREATE_RAILWAY_LANE ? "on" : "off", co - repCreateOverlaps));
        repCreateLanes = cl;
        repCreateCalls = cc;
        repCreateOverlaps = co;
        // Lane waits by name and the short saved data lanes.
        StringBuilder lb = new StringBuilder();
        for (java.util.Map.Entry<String, java.util.concurrent.atomic.AtomicLong> e : gate.laneWaitNs.entrySet()) {
            long cur = e.getValue().get();
            long d = cur - repLaneWait.getOrDefault(e.getKey(), 0L);
            repLaneWait.put(e.getKey(), cur);
            if (d >= 1_000_000L) lb.append(' ').append(e.getKey()).append('=').append(d / 1_000_000L).append("ms");
        }
        if (lb.length() > 0) b.append("; LANE by name:").append(lb);
        b.append(modLaneWaits());
        b.append(String.format(java.util.Locale.ROOT, "; short saved data lanes (%s): given back %d, queued behind a waiter %d",
            Threads.SAVED_DATA_SHORT ? "on" : "off", gate.shortReleases - repShortRel, gate.shortYields - repShortYield));
        repShortRel = gate.shortReleases;
        repShortYield = gate.shortYields;
        repSLT = gate.serverLaneTakes;
        repSLW = gate.serverLaneWaits;
        repSLN = gate.serverLaneWaitNanos;
        repSLP = gate.serverLanePassed;
        repLanes = sl;
        repOverlaps = so;
        long runs = gate.stepRuns - repStepRuns, sn = gate.stepNanos - repStepNanos;
        repStepRuns = gate.stepRuns;
        repStepNanos = gate.stepNanos;
        repWaitAt = now;
        LOG.info(String.format(java.util.Locale.ROOT, "[free] part 1e waits over %.1f s, all region threads:%s; Server thread chunk steps %d, %.0f ms in their bodies",
            secs, b.length() == 0 ? " none" : b.toString(), runs, sn / 1e6));
    }

    /** The progress signature of the wait for the park (see {@link #PARK_LIMIT_NS}). */
    private long progress() {
        // only the work of regions the wait is still for (asked to park, still ticking), and the chunk steps served (what such a region
        // may wait for). Grants and steps of regions already parked, or of others still running, no longer hide a region that hangs.
        long s = stepsPolled;
        for (RegionData d : lastLive) if (gate.parkPending(d.region)) s += RegionWatchdog.stepsOf(d);
        return s;
    }

    /** While the Server thread waits for regions: the chunk steps and the chunk executor's tasks, which region threads may wait for. */
    /** Chunk steps served while the Server thread waits for a saved data lane inside a step (Gate.serverLane). */
    void serveSteps() {
        stepsPolled += steps.poll(gate, null);
    }

    private void serve() {
        stepsPolled += steps.poll(gate, null);
        for (ServerLevel level : server.getAllLevels()) {
            for (int i = 0; i < 64 && level.getChunkSource().pollTask(); i++) serveRuns++;
        }
    }

    /**
     * -Druby.free.parkServe, "one" (default) or "batch" (the old {@link #serve} in the park).
     * <p>The park of free mode is a barrier: every region ends its tick and waits until the Server thread has run the window. While it
     * waited, the Server thread ran chunk work in batches (the steps, then up to 64 tasks per level and loop: 192 with three levels), and
     * only looked again whether all regions had parked after a whole batch. With a heavy chunk load (Prominence II: 210k to 230k chunk
     * tasks per 17 s) every region that had already parked waited for the rest of that batch: the window park grew to 60 to 95 ms per
     * global tick, and every region's tick rate fell with it, also in regions without any chunk work.
     */
    private static final boolean PARK_SERVE_ONE = !"batch".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.parkServe"), "one"));

    /**
     * Chunk work in the park, one task at a time. Before each task (and after the steps) it looks whether every region has
     * parked; then it takes them all at once and returns true, and the window opens without waiting for more chunk work. The tasks
     * left over run where the original runs them, in waitUntilNextTick, while the regions tick: chunk work then overlaps the region
     * ticks instead of holding them. While a region still ticks, the work goes on as before (a region may wait for a chunk task, so
     * the Server thread must keep serving until it parks). One task is not interrupted: its own length stays in the park.
     * <p>{@code all} is false while only the regions behind schedule are asked to park; then the others are asked as soon as those
     * stopped ticking, also between two tasks.
     */
    private boolean serveInPark(boolean all) {
        stepsPolled += steps.poll(gate, null);
        if (!all) all = gate.windowPark(false);
        if (all && gate.tryTakeAll()) return true;
        int left = 64 * 3;
        boolean any = true;
        while (any && left > 0) {
            any = false;
            for (ServerLevel level : server.getAllLevels()) {
                if (!level.getChunkSource().pollTask()) continue;
                serveRuns++;
                parkTasks++;
                any = true;
                left--;
                if (!all) all = gate.windowPark(false);
                if (all && gate.tryTakeAll()) return true;
            }
        }
        return false;
    }

    /**
     * Chunk work while the window STOP is asked, one task at a time as {@link #serveInPark} does; before each task it looks whether
     * the STOP can be taken (every region at a safe point or its tick end) and then returns true with {@link #stoppedList} set. A region may
     * wait for a chunk task or step to reach its next safe point, so the work goes on until then.
     */
    private boolean serveInStop() {
        stepsPolled += steps.poll(gate, null);
        if ((stoppedList = gate.tryStopWindow()) != null) return true;
        int left = 64 * 3;
        boolean any = true;
        while (any && left > 0) {
            any = false;
            for (ServerLevel level : server.getAllLevels()) {
                if (!level.getChunkSource().pollTask()) continue;
                serveRuns++;
                parkTasks++;
                any = true;
                left--;
                if ((stoppedList = gate.tryStopWindow()) != null) return true;
            }
        }
        return false;
    }

    /** From a pool thread: its region tick threw. The Server thread ends the server with it, as the original does with a crash in a tick. */
    void fail(Throwable t, RegionData d) {
        if (failure == null) {
            failedIn = String.valueOf(d);
            failure = t;
        }
        LOG.error("[free] region tick of {} failed on {}", d, Thread.currentThread().getName(), t);
        LockSupport.unpark(thread);
        if (scheduler != null) scheduler.wake();
    }

    boolean failed() {
        return failure != null;
    }

    private void throwIfFailed() {
        Throwable f = failure;
        if (f == null) return;
        if (f instanceof net.minecraft.ReportedException r) throw r;
        throw new net.minecraft.ReportedException(net.minecraft.CrashReport.forThrowable(f, "Ticking region " + failedIn));
    }

    void stopFor(String why) {
        stopReasons.computeIfAbsent(why, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
    }

    /**
     * Server thread, when the loop of runServer ends (Forge: before ServerStoppingEvent; both: before stopServer, and on a crash before
     * the crash report), and again at the head of stopServer: the pool ends after its current ticks; nothing new goes to the window
     * queue. Only the first call does anything.
     */
    public static void stopping(MinecraftServer server) {
        Global g = current;
        if (g == null || g.server != server || g.scheduler == null || !g.looping) return;
        g.shutdown();
    }

    private void shutdown() {
        looping = false;
        scheduler.stopTaking();
        long t0 = System.nanoTime();
        boolean taken = false;
        gate.serverWaits = true;
        try {
            gate.windowPark(true);
            while (!(taken = gate.tryTakeAll())) {
                serve();
                if (System.nanoTime() - t0 > 30_000_000_000L) {
                    LOG.error("[free] regions did not stop in 30 s: {}", gate.waits());
                    break;
                }
                LockSupport.parkNanos(this, WAIT_PARK_NS);
            }
        } finally {
            gate.serverWaits = false;
        }
        boolean ended;
        if (taken) {
            // The regions are held; the level's own source continues the sequence where they left it.
            giveBackRandoms();
            gate.releaseWindow();
            ended = scheduler.join(5_000);
        } else {
            // after the timeout a region may still be ticking and drawing its numbers. Its parkWanted stays, so it does not
            // start another tick, and pool threads end at their next take (stopTaking). Only when every pool thread has ended is nothing
            // drawing any more: then the level's source takes the state over. Otherwise the regions keep their sources (the original
            // one is never handed a state that is being changed) and the halt below ends the process.
            gate.releaseServer();
            ended = scheduler.join(5_000);
            if (ended) giveBackRandoms();
            else LOG.error("[free] region threads still run after the stop timeout; their random sources are not given back to the levels");
        }
        scheduler.finishWatchdog();
        if (!ended) haltIfStuck();
        // What came in for the window last runs now, as the original runs pending tasks while it stops. not while a region
        // thread still runs, since these tasks would then change the world beside it.
        int left = queue.size();
        if (ended) {
            // fix: no region thread runs any more; tick writes still in the mailboxes go into the maps before the levels save.
            regionsRun = false;
            for (ServerLevel level : server.getAllLevels()) {
                FreeLevel fl = FreeLevel.of(level);
                if (fl != null) RegionTicks.drainAll(fl);
            }
        }
        if (ended) queue.run(server, Long.MAX_VALUE / 4, false);
        else LOG.warn("[free] {} queued window tasks are not run at stop: region threads still run", left);
        LOG.info("[free] part 1e stopped: pool threads ended {}, {} queued tasks run at stop", ended, ended ? left : 0);
    }

    private void giveBackRandoms() {
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.random.giveBack();
        }
    }

    /** How long the stop may take after region threads did not end, before the process is halted (0 = never). */
    static final long STOP_HALT_MS = Long.getLong(rustcore.RubyProperties.key("ruby.free.stopHaltMs"), 90_000L);

    /**
     * A region thread that hangs keeps the chunks it uses busy, and the original stop then waits for them without end: its loop
     * that waits for the chunk saves sets nextTickTime every round, so the original watchdog, which used to end such a server, never
     * fires. Previously the original watchdog ended the server at the same moment as the park timeout; now the hang is declared
     * 10 s earlier than the watchdog would, the stop gets its chance to save, and if it does not finish within STOP_HALT_MS this does
     * what the original watchdog does: log the stacks and halt with status 1.
     */
    private static void haltIfStuck() {
        if (STOP_HALT_MS <= 0) return;
        // Singleplayer: the stop runs while the client waits (IntegratedServer.halt); halting would end the whole game, so only the stacks
        // are logged, and the game waits as the original integrated server (which has no watchdog) would.
        boolean dedicated = rustcore.Platform.get().dedicatedServer();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(STOP_HALT_MS);
            } catch (InterruptedException e) {
                return;
            }
            StringBuilder b = new StringBuilder();
            for (java.util.Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                Thread th = e.getKey();
                if (!th.getName().startsWith("Server")) continue;
                b.append("\n").append(th.getName()).append(" (").append(th.getState()).append(")");
                for (StackTraceElement el : e.getValue()) b.append("\n\tat ").append(el);
            }
            if (!dedicated) {
                LOG.error("[free] the singleplayer server did not stop within {} s after region threads did not end (-Druby.free.stopHaltMs); "
                    + "not halting the game{}", STOP_HALT_MS / 1000, b);
                return;
            }
            LOG.error("[free] the server did not stop within {} s after region threads did not end (-Druby.free.stopHaltMs); halting as the "
                + "original watchdog would{}", STOP_HALT_MS / 1000, b);
            Runtime.getRuntime().halt(1);
        }, "ruby stop watchdog");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Lockstep keeps the original server queue and idle polling outside level batches.
     * Otherwise server-bound tasks (packets, server.execute from other threads) run in the next window while the loop of free mode runs. A thread that
     * read looping as false just before the switch can still put its task into the server's own queue after the first drain; such a task
     * never runs outside the window ({@link #pollWindow} keeps the original pollTask from running it). It runs at the next window open
     * ({@link #tickFree}), and WindowQueue.run and runNext take the server's own queue again before each window task, so one that arrives
     * while the window runs still runs before the later tasks its thread put here: the tasks of one thread keep their order inside the
     * loop. Not at stop ({@link #shutdown}): looping is false again there, so the server's own queue gets new tasks that come after the
     * ones still here, and it is left to the original pollTask after them; a task left over from the switch that only arrived then (it
     * had the whole run to arrive) would run after its thread's later window tasks.
     */
    public static boolean tellWindow(Object loop, Runnable task) {
        Global g = current;
        if (g == null || !g.looping || loop != g.server || Lockstep.on()) return false;
        g.queue.add(task);
        return true;
    }

    /**
     * Head of BlockableEventLoop.pollTask. In lockstep only a live batch blocks server polling.
     * Otherwise -1: not the server of free mode while its loop runs, the original goes on. Otherwise the original
     * is never run (0: nothing ran, 1: a task ran). Inside the window the server's tasks wait in the window queue, so managedBlock on the
     * Server thread (for example reloadResources, which waits for work it posted to the server) takes them from there; first those that
     * still reached the server's own queue (see {@link #tellWindow}). Outside the window regions run, so no server task runs anywhere,
     * not even one in the server's own queue: MinecraftServer.pollTask still polls the chunk sources after this.
     */
    public static int pollWindow(Object loop) {
        Global g = current;
        if (g == null || !g.looping || loop != g.server) return -1;
        // Lockstep has no workers between ticks. Let the original idle loop handle
        // commands (including freeze) there, but never inside a parallel batch.
        if (Lockstep.on()) return g.inBatch || Thread.currentThread() != g.thread ? 0 : -1;
        if (!g.globalOpen || Thread.currentThread() != g.thread) return 0;
        return g.queue.runNext(g.server) ? 1 : 0;
    }

    /**
     * Head of submit, submitAsync (and so executeBlocking) of the server on a region thread inside a unit. The original runs such a call
     * at once when it comes from the Server thread outside a task, and region code was on the Server thread there. Queued for the window
     * instead, a caller that waits for it (executeBlocking, submit(...).join()) would never park, and the window would wait for it. So the
     * call runs here at once, with all other regions stopped. 0: not such a call, the original goes on. Otherwise the caller runs the task;
     * the STOP lasts until the unit ends unless the caller then calls {@link #endHere} with the value.
     */
    /** ServerTaskMixin.execute: the POI task of onBlockStateChange on the own region runs under LEAF only (Threads.poiHere). */
    /** Head of server.execute: a task that would queue itself again without end if run in place here (Threads.taskLoops). */
    public static boolean loopsHere(Object loop, Runnable task) {
        Global g = current;
        return g != null && g.looping && loop == g.server && Threads.taskLoops(task);
    }

    public static boolean poiHere(Object loop, Runnable task) {
        Global g = current;
        // Only lambdas of ServerLevel (the POI remove / add; a lambda a mixin adds to ServerLevel passes too): a task of another class sent
        // from inside onBlockStateChange keeps the STOP. The guard that matters is Threads.poiAlone (no other region within 3 sections).
        return g != null && g.looping && loop == g.server && Threads.poiHere() && task.getClass().getNestHost() == net.minecraft.server.level.ServerLevel.class;
    }

    public static int runHere(Object loop) {
        Global g = current;
        if (g == null || !g.looping || loop != g.server) return 0;
        return Threads.stopAllForTask();
    }

    /**
     * After a task without a result that {@link #runHere} let run in place: a STOP taken for this task alone is given back; one the unit
     * held before, or one a stopAll inside the task wants until the unit ends, stays.
     */
    public static void endHere(int here) {
        Threads.endTask(here);
    }

    /** Sums of the holder cache and LEAF depth counters of all pool threads at the last report. Scheduler.replace carries a replaced thread's counts into the fresh one; a change is still clamped at 0. */
    private long repCalls, repHits, repOuter, repNested, repWrong;

    private void report() {
        long n = Math.max(1, ticks);
        long mailed = TICK_MAIL.getAndSet(0);
        int mailWaiting = 0;
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null && !fl.synchronizedTicks()) mailWaiting += RegionTicks.pending(fl);
        }
        long grants, waits, nested;
        synchronized (gate) {
            grants = gate.grants;
            waits = gate.waits;
            nested = gate.nested;
        }
        LOG.info(String.format(java.util.Locale.ROOT,
            "[free] global tick %d: %d ticks, stop %.2f ms/tick (%d waits), window %.2f, regions %.2f, chunk part %.2f ms/tick, longest %.1f ms; "
                + "steps inline %d nested %d queued %d polled %d off-thread %d pending %d, server foreign writes %d, tick mail %d (waiting %d), saves as steps %d queued %d; unit retries %d, parked turns %d; "
                + "gate grants %d waits %d nested %d; window queue ran %d late %d; eligible %.3f, spawn chunks %.3f ms/tick%s",
            server.getTickCount(), ticks, stopNanos / 1e6 / n, stopWaits, windowNanos / 1e6 / n, regionNanos / 1e6 / n, chunkNanos / 1e6 / n,
            longestTick / 1e6, stepsInline, stepsNested, stepsQueued, stepsPolled, stepsOff, steps.pending(), foreignWrites, mailed, mailWaiting, savesInline, savesQueued, unitRetries, turnsParked,
            grants - reportGrants, waits - reportWaits, nested, queue.ran - reportRan, queue.late - reportLate, eligibleNanos / 1e6 / n, spawnChunksNanos / 1e6 / n,
            "; " + FreeLevel.prefilterReport()));
        reportRan = queue.ran;
        reportLate = queue.late;
        eligibleNanos = spawnChunksNanos = 0;
        if (THREADS && scheduler != null) {
            StringBuilder b = new StringBuilder();
            for (java.util.Map.Entry<String, java.util.concurrent.atomic.AtomicLong> e : stopReasons.entrySet()) b.append(e.getKey()).append("=").append(e.getValue().getAndSet(0)).append(" ");
            long chunkWaits = 0, enters = 0, stops = 0, leaks = 0, calls = 0, hits = 0, outer = 0, nestedLeaf = 0;
            for (RegionThread t : scheduler.threads) {
                // Holder cache and LEAF depth counters: plain fields of each thread, never reset (only the owner writes them); the report prints the change.
                calls += t.holders.calls;
                hits += t.holders.hits;
                outer += t.leaf.outer;
                nestedLeaf += t.leaf.nested;
                chunkWaits += t.chunkWaits;
                enters += t.enters;
                stops += t.stops;
                leaks += t.leafLeaks;
                t.chunkWaits = t.enters = t.stops = 0;
            }
            LOG.info(String.format(java.util.Locale.ROOT, "[free] part 1e: %s; window park %.2f ms/tick (longest %.1f ms), served %d chunk tasks; region chunk waits %d, enters %d, stops %d (%s), local commands %d, command blocks in the window %d (%d kept), LEAF leaks %d+%d; queue %d waiting, %d late to the server queue; long waits for the park %d (longest %.1f s); failed %s",
                scheduler.report(), parkNanos / 1e6 / n, longestPark / 1e6, serveRuns, chunkWaits, enters, stops, b.toString().trim(), LocalCommands.local.getAndSet(0), LocalCommands.windowed.getAndSet(0), LocalCommands.kept.getAndSet(0), leaks, leafServer, queue.size(), slipped + queue.slipped, longParks, longestLongPark / 1e9, failure != null));
            longParks = longestLongPark = 0;
            LOG.info(String.format(java.util.Locale.ROOT, "[free] part 1e park split, per global tick: regions still ticking %.2f ms, all parked and waiting for the Server thread %.2f ms; serve in the park %.2f ms (longest call %.1f ms, %d chunk tasks, mode %s); window %.2f ms, chunk part %.2f ms",
                parkRegionsNanos / 1e6 / n, parkLagNanos / 1e6 / n, parkServeNanos / 1e6 / n, longestServe / 1e6, parkTasks, PARK_SERVE_ONE ? "one" : "batch", windowNanos / 1e6 / n, chunkNanos / 1e6 / n));
            parkRegionsNanos = parkLagNanos = parkServeNanos = longestServe = parkTasks = 0;
            waitReport();
            if (rustcore.mods.RailIndex.queries.get() + rustcore.mods.WireIndex.nets.get() > 0)
                LOG.info("[free] mod indexes: rail queries {}, nodes given {} of {}, missed {}; wire networks ticked {} of {}, missed {}", rustcore.mods.RailIndex.queries.getAndSet(0),
                    rustcore.mods.RailIndex.given.getAndSet(0), rustcore.mods.RailIndex.walked.getAndSet(0), rustcore.mods.RailIndex.missed,
                    rustcore.mods.WireIndex.ticked.getAndSet(0), rustcore.mods.WireIndex.nets.getAndSet(0), rustcore.mods.WireIndex.missed);
            if (LandWait.waits > 0) LOG.info("[free] teleports that waited for land while the regions went on: {}, longest {} ms", LandWait.waits, LandWait.longest / 1_000_000L);
            if (rustcore.mods.LeafWait.waited.get() > 0) LOG.info("[free] leaves waiting for their land: {} aside, {} back", rustcore.mods.LeafWait.waited, rustcore.mods.LeafWait.back);
            long wrong = HolderCache.wrong();
            LOG.info(String.format(java.util.Locale.ROOT, "[free] part 1e calls, per global tick, all regions summed: chunk lookups %.1f (holder cache hits %.1f, wrong %d new, %d total), LEAF outer %.1f nested %.1f (A5 cache %s, A6 depth %s, region-ticks.csv %d columns)",
                Math.max(0, calls - repCalls) / (double) n, Math.max(0, hits - repHits) / (double) n, wrong - repWrong, wrong, Math.max(0, outer - repOuter) / (double) n,
                Math.max(0, nestedLeaf - repNested) / (double) n, HolderCache.ON ? "on" : "off", Threads.LEAF_DEPTH ? "on" : "off", !RegionReport.ON ? 0 : RegionReport.CPU ? 5 : 4));
            repWrong = wrong;
            repCalls = calls;
            repHits = hits;
            repOuter = outer;
            repNested = nestedLeaf;
            parkNanos = longestPark = serveRuns = 0;
        }
        reportGrants = grants;
        reportWaits = waits;
        ticks = stopWaits = stopNanos = windowNanos = regionNanos = chunkNanos = longestTick = 0;
        savesInline = stepsInline = stepsNested = stepsQueued = stepsPolled = stepsOff = savesQueued = unitRetries = turnsParked = 0;
        foreignWrites = 0;
    }

    // Region ticks (in turn on the Server thread in window mode).

    boolean beginTurn(Region r) {
        if (gate.beginTick(turn, r)) return true;
        turnsParked++;
        return false;
    }

    void endTurn() {
        gate.endTick(turn);
    }

    /** One unit of the region whose tick runs. It cannot wait for itself on this thread: it serves the steps that want its region first. */
    @Override
    public void unit(Runnable body) {
        for (int i = 0; !gate.tryBeginUnit(turn); i++) {
            unitRetries++;
            int ran = steps.poll(gate, turn);
            stepsPolled += ran;
            if (ran == 0 && i > 1000) throw new IllegalStateException("[free] " + turn.own + " cannot start a unit: " + gate.waits());
        }
        try {
            body.run();
        } finally {
            gate.endUnit(turn);
        }
    }

    // Steps.

    /**
     * fix (RegionTicks mailbox): may the calling thread, which is no region thread of a ticking region, write the tick maps of r now?
     * Without region threads (window mode, before the start, after the stop) yes, as before. The Server thread when it holds r (a step for
     * it, the inline turn) or the STOP (the window). Any other thread no while region threads run. Cheap: the Server thread reads its own
     * held lists without the lock (Gate.serverHoldsUnlocked).
     */
    public static boolean mayWrite(Region r) {
        Global g = current;
        if (g == null || !THREADS) return true;
        if (Thread.currentThread() == g.thread) return !g.regionsRun || g.globalOpen || g.gate.serverHoldsUnlocked(r, g.turn);
        return !g.regionsRun;
    }

    /** Is the calling thread the Server thread outside the window while region ticks may run (a chunk step, an inline turn)? */
    public static boolean stepOnServer() {
        Global g = current;
        return g != null && THREADS && Thread.currentThread() == g.thread && g.regionsRun && !g.globalOpen && !Lockstep.on();
    }

    /** fix: a tick write went to a region mailbox; counted for the report, its call site logged once (INFO). */
    static void tickMailed(String site) {
        TICK_MAIL.incrementAndGet();
        logSite(MAIL_SITES, site, null, false);
    }

    /** Call sites whose stack was logged (site and the frames above it), at most SITE_LOGS per kind. */
    private static final java.util.Set<String> FOREIGN_SITES = java.util.concurrent.ConcurrentHashMap.newKeySet(), MAIL_SITES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final int SITE_LOGS = 32;
    /** Stack walks per call site, at most MAX_SITE_WALKS (a site that keeps coming does not walk its stack every time). */
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger> SITE_WALKS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_SITE_WALKS = 64;

    /**
     * Logs the stack of a call site once (per distinct caller frames). Allocation-free once the caps are reached: a full set or a site
     * past its walks returns before any allocation (the site's counter exists after its first call; the lambda captures nothing).
     */
    private static void logSite(java.util.Set<String> logged, String site, Region target, boolean foreign) {
        if (logged.size() >= SITE_LOGS) return;
        java.util.concurrent.atomic.AtomicInteger walks = SITE_WALKS.get(site);
        if (walks == null) walks = SITE_WALKS.computeIfAbsent(site, k -> new java.util.concurrent.atomic.AtomicInteger());
        if (walks.get() >= MAX_SITE_WALKS) return;
        walks.incrementAndGet();
        String key = site + " " + StackWalker.getInstance().walk(fs -> fs.skip(3).limit(10)
            .map(f -> f.getClassName() + "." + f.getMethodName() + ":" + f.getLineNumber()).collect(java.util.stream.Collectors.joining(" < ")));
        if (logged.size() >= SITE_LOGS || !logged.add(key)) return;
        if (foreign) {
            LOG.warn("[free] server foreign write at {}: the Server thread wrote into {} without holding it while regions run (safety net, "
                + "behaviour unchanged; shown once per call site)", site, target, new Throwable("server foreign write"));
        } else {
            LOG.info("[free] tick write posted to a region mailbox at {} on {} (fix: applied by the region's holder; shown once per call site)", site,
                Thread.currentThread().getName(), new Throwable("tick mail"));
        }
    }

    /**
     * safety net, always on, changes nothing: a block write into a chunk (LevelChunkMixin) by the Server thread while region threads
     * run, outside the window, into a region it does not hold races with that region's own tick. Counted as "server foreign writes" in the
     * report and logged with a stack once per call site (WARN). Tick writes no longer race: they go to the region's mailbox ("tick mail").
     */
    public static void checkServerWrite(Region target, String site) {
        Global g = current;
        if (g == null || !THREADS || target == null || Thread.currentThread() != g.thread || !g.regionsRun || g.globalOpen) return;
        if (g.gate.serverHoldsUnlocked(target, g.turn)) return;
        g.foreignWrites++;
        if (RegionReport.ON) g.foreignSite(site, false);
        logSite(FOREIGN_SITES, site, target, true);
    }

    /**
     * Shadow audit (-Druby.report=on only), Server thread in the window: a block write into a region whose tick was still running
     * at this window's grace (RegionData.repShadowAsk). Under full park the window waits for that tick's end, so the write is safe; under window STOP the
     * region is stopped mid-tick there, so these are the Server-thread touches to track, counted by site (tagged "window
     * into mid-tick"). Lockstep never opens the shadow audit (windowAsk stays 0).
     */
    private void windowWrite(Object level, int blockX, int blockZ, String site) {
        long ask = windowAsk;
        if (ask == 0 || Lockstep.on()) return;
        FreeLevel fl = FreeLevel.of(level);
        if (fl == null) return;
        RegionData d = fl.zoneAt(blockX, blockZ);
        // In a window held by the STOP these writes really land in a region stopped mid-tick (the Lootr case).
        if (stopWindow()) {
            if (d == null || parked(d.region)) return;
            windowMidTick++;
            foreignSite(site, true);
            return;
        }
        if (d == null || d.repShadowAsk != ask) return;
        windowMidTick++;
        foreignSite(site, true);
    }

    /**
     * Server thread (-Druby.report=on only): foreign writes (outside the window) and window writes into regions mid-tick at the
     * grace, counted by call site and its callers (rustcore frames left out, the next 6), at most {@link #FOREIGN_KEYS} distinct keys per
     * report period (more are counted as "other").
     */
    private final java.util.HashMap<String, long[]> foreignBySite = new java.util.HashMap<>();
    private long foreignOther, windowMidTick, foreignCounted;
    private static final int FOREIGN_KEYS = 64;

    private void foreignSite(String site, boolean window) {
        if (!window) foreignCounted++;
        String key = (window ? "[window into mid-tick] " : "") + site + " < " + StackWalker.getInstance().walk(fs -> fs
            .filter(f -> !f.getClassName().startsWith("rustcore."))
            .limit(6).map(f -> f.getClassName() + "." + f.getMethodName() + ":" + f.getLineNumber()).collect(java.util.stream.Collectors.joining(" < ")));
        long[] c = foreignBySite.get(key);
        if (c == null) {
            if (foreignBySite.size() >= FOREIGN_KEYS) {
                foreignOther++;
                return;
            }
            foreignBySite.put(key, c = new long[1]);
        }
        c[0]++;
    }

    /** The report line of the foreign write sites since the last one (top 8 by count), or null when there were none; resets. */
    String foreignSitesReport() {
        if (foreignBySite.isEmpty() && foreignOther == 0) return null;
        StringBuilder b = new StringBuilder(String.format(java.util.Locale.ROOT,
            "[report] server foreign writes %d (outside the window); window writes into regions mid-tick at the grace (Stage 2 shadow) %d; at %d sites%s; top:",
            foreignCounted, windowMidTick, foreignBySite.size(), foreignOther > 0 ? " (+" + foreignOther + " at further sites)" : ""));
        foreignBySite.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0])).limit(8)
            .forEach(e -> b.append("\n[report]   ").append(e.getValue()[0]).append(" x ").append(e.getKey()));
        foreignBySite.clear();
        foreignOther = windowMidTick = foreignCounted = 0;
        return b.toString();
    }

    /** As above, by block position, for hooks outside this package (LevelChunkMixin). The cheap Server-thread test comes first. */
    public static void checkServerWrite(Object level, int blockX, int blockZ, String site) {
        Global g = current;
        if (g == null || !THREADS || Thread.currentThread() != g.thread || !g.regionsRun) return;
        if (g.globalOpen) {
            if (RegionReport.ON) g.windowWrite(level, blockX, blockZ, site);
            return;
        }
        FreeLevel fl = FreeLevel.of(level);
        if (fl == null) return;
        checkServerWrite(fl.zoneAt(blockX, blockZ).region, site);
    }

    /** On the Server thread: does it hold this region already (inside a step for it, or holding the STOP in the window)? */
    private boolean serverUses(Region r) {
        return gate.mayTouch(gate.server, r);
    }

    private void runAsStep(FreeLevel fl, long section, long chunk, Runnable body) {
        if (Thread.currentThread() != thread) {
            stepsOff++;
            body.run();
            return;
        }
        if (serverUses(fl.land.owner(section))) {
            stepsNested++;
            body.run();
            return;
        }
        Gate.Step step = new Gate.Step(section, fl, chunk, () -> fl.land.owner(section), null, body);
        if (steps.runOrQueue(step, turn)) stepsInline++;
        else stepsQueued++;
    }

    private static FreeLevel windowLevel(ServerLevel level) {
        if (!WINDOW) return null;
        Global g = current;
        if (g == null || Thread.currentThread() != g.thread) return null;
        return FreeLevel.of(level);
    }

    /** The executor of an async chunk body: what it runs becomes a step of the chunk's section. */
    public static Executor wrap(ServerLevel level, ChunkPos pos, Executor ex) {
        if (!WINDOW || never != null) return ex;
        // Decided when the body runs, not when it is queued: a chunk step queued before free regions started (late install) still runs
        // as a step once they run. Before that it runs as the original.
        return new StepExecutor(level, FreeLevel.sectionOfChunk(pos.x, pos.z), pos.toLong(), ex, null);
    }

    /**
     * protoChunkToFullChunk's body with ModernFix: wrap, and what the body's step hands to the ChunkMap's main thread executor
     * becomes a step of the same section too (StepCarryMixin). ModernFix's bugfix.chunk_deadlock redirects that thenApplyAsync to its
     * createSurrogateFuture: it waits with f.thenComposeAsync(identity, executor), which gets this step, and then runs the body with
     * thenApplyAsync on the main thread executor, submitted from inside the step when the wait completes; so the body runs as the step it is
     * without ModernFix, and ModernFix's own future and deadlock fix stay. Without ModernFix this is wrap.
     */
    public static Executor wrapCarrying(ServerLevel level, ChunkPos pos, Executor ex, Executor main) {
        Executor w = wrap(level, pos, ex);
        return w instanceof StepExecutor s && Surrogate.ON ? s.carrying(main) : w;
    }

    /** ModernFix's createSurrogateFuture is merged into ChunkMap (bugfix.chunk_deadlock on); looked at once, after ChunkMap is loaded. */
    private static final class Surrogate {
        static final boolean ON = java.util.Arrays.stream(net.minecraft.server.level.ChunkMap.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().endsWith("createSurrogateFuture"));
    }

    /**
     * The carrying body that runs now on this thread: its level and section, and the main thread executor it carries to. It is set
     * whether or not free regions run when the body runs, so that what the body hands on is decided when that runs too (late install).
     */
    private record Carry(ServerLevel level, long s, long c, Executor to) {}
    private static final ThreadLocal<Carry> CARRY = new ThreadLocal<>();

    /** StepCarryMixin: the task the ChunkMap's main thread executor gets, as a step of the section whose carrying step runs now. */
    public static Runnable carried(Object loop, Runnable task) {
        Carry k = CARRY.get();
        if (k == null || k.to != loop) return task;
        // Decided when the carried task runs, not when it is queued: queued while the verdict is pending, it still runs as a step of the
        // section once free regions run in this level; before that it runs as the original.
        return () -> {
            Global g = current;
            FreeLevel fl = g != null ? FreeLevel.of(k.level) : null;
            if (fl == null) task.run();
            else g.runAsStep(fl, k.s, k.c, task);
        };
    }

    /**
     * The executor wrap gives: when the Runnable runs (not when it is queued), it runs as a step of the owner region of section s if free
     * regions run in this level by then, else as the original.
     */
    public static final class StepExecutor implements Executor {
        private final ServerLevel level;
        private final long s, c;
        private final Executor inner;
        private final Executor carryTo;

        private StepExecutor(ServerLevel level, long s, long c, Executor inner, Executor carryTo) {
            this.level = level;
            this.s = s;
            this.c = c;
            this.inner = inner;
            this.carryTo = carryTo;
        }

        StepExecutor carrying(Executor main) {
            return new StepExecutor(level, s, c, inner, main);
        }

        @Override
        public void execute(Runnable r) {
            inner.execute(() -> {
                Global g = current;
                FreeLevel fl = g != null ? FreeLevel.of(level) : null;
                Runnable body = carryTo == null ? r : () -> {
                    Carry before = CARRY.get();
                    CARRY.set(new Carry(level, s, c, carryTo));
                    try {
                        r.run();
                    } finally {
                        if (before == null) CARRY.remove();
                        else CARRY.set(before);
                    }
                };
                if (fl == null) body.run();
                else g.runAsStep(fl, s, c, body);
            });
        }
    }

    /**
     * For a method that runs synchronously: true if it was handled here (ran as a step, which calls it again, or queued); false means
     * the caller goes on with the original body now (already inside a step for this region, in the window, or not in window/free mode).
     */
    public static boolean asStep(ServerLevel level, int cx, int cz, Runnable again) {
        FreeLevel fl = windowLevel(level);
        if (fl == null) return false;
        Global g = current;
        long s = FreeLevel.sectionOfChunk(cx, cz);
        if (g.serverUses(fl.land.owner(s))) return false;
        g.runAsStep(fl, s, ChunkPos.asLong(cx, cz), again);
        return true;
    }

    /**
     * ChunkMap.save (guard at the bottom): null means save now (the Server thread holds the owner); otherwise the result
     * of the save run as a step, or false if it had to be queued.
     */
    public static Boolean saveStep(ServerLevel level, ChunkAccess chunk, BooleanSupplier again, boolean scan) {
        // A clean chunk only flushes its POI column (LEAF data, not the region's) and returns false. processUnloads asks this of
        // every loaded chunk every tick, so it does not become a step (the cheap field first).
        if (!chunk.isUnsaved()) return null;
        FreeLevel fl = windowLevel(level);
        if (fl == null) return null;
        ChunkPos pos = chunk.getPos();
        Global g = current;
        long s = FreeLevel.sectionOfChunk(pos.x, pos.z);
        if (g.serverUses(fl.land.owner(s))) return null;
        boolean[] out = {false};
        Gate.Step step = new Gate.Step(s, fl, pos.toLong(), () -> fl.land.owner(s), null, () -> out[0] = again.getAsBoolean());
        if (g.steps.runOrQueue(step, g.turn)) {
            g.stepsInline++;
            g.savesInline++;
            return out[0];
        }
        g.savesQueued++;
        // The original save of an unsaved full chunk returns true; the scan then counts it and puts the 10 s cooldown, so the chunk is
        // not queued again every tick. A chunk not of type LEVELCHUNK may return false in the original, so it keeps false.
        return scan && chunk.getStatus().getChunkType() == net.minecraft.world.level.chunk.ChunkStatus.ChunkType.LEVELCHUNK;
    }

    /** Head of the chunk executor's pollTask: true if queued steps ran. */
    public static boolean pollSteps() {
        Global g = current;
        if (!WINDOW || g == null || Thread.currentThread() != g.thread) return false;
        int n = g.steps.poll(g.gate, g.turn);
        g.stepsPolled += n;
        return n > 0;
    }
}
