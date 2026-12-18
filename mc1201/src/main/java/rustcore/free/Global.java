package rustcore.free;

import com.mojang.logging.LogUtils;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.slf4j.Logger;
import rustcore.free.ChunkWait.Why;

/** Runs the server-thread window, region scheduling and chunk-step pump.
 * Gate ownership serializes world access: each chunk step enters its section's current owner in per-section FIFO order.
 * A window may hold safe points instead of tick ends; defer tick-boundary upkeep for any region stopped mid-tick. */
public final class Global implements Units {
    static final Logger LOG = LogUtils.getLogger();
    /** Free mode: region ticks run on pool threads on their own clocks. */
    public static final boolean THREADS = Free.ON && "free".equals(Free.MODE);
    public static final boolean WINDOW = Free.ON && ("window".equals(Free.MODE) || THREADS);
    static final int POOL = Math.max(1, Integer.getInteger(rustcore.RubyProperties.key("ruby.free.threads"), 14));
    private static final long QUEUE_BUDGET_NS = Long.getLong(rustcore.RubyProperties.key("ruby.free.queueMs"), 10L) * 1_000_000L;
    private static final long STOP_LIMIT_NS = 60_000_000_000L;
    /** Max park duration in server-thread wait loops; gate/step/task events unpark early. */
    private static final long WAIT_PARK_NS = 1_000_000L;
    private static final long PARK_LIMIT_NS = Math.max(1L, Long.getLong(rustcore.RubyProperties.key("ruby.free.parkLimitMs"), 60_000L)) * 1_000_000L;
    private static final long PARK_MAX_NS = Math.max(0L, Long.getLong(rustcore.RubyProperties.key("ruby.free.parkMaxMs"), 600_000L)) * 1_000_000L;
    private static final long PARK_NOTE_NS = 10_000_000_000L;
    static final long KEEP_BEHIND_MS = 10_000L;
    private static volatile Global current;

    final MinecraftServer server;
    final Thread thread;
    public final Steps steps = new Steps();
    public final Gate gate;
    final Ctx turn = new Ctx("Turn", false);
    public final WindowQueue queue = new WindowQueue();
    Scheduler scheduler;
    volatile boolean looping;
    /** True while region threads are live; non-owning threads must route tick writes via mailboxes. */
    volatile boolean regionsRun;
    /** Server thread only: true inside a free-mode window while all regions are parked or held at a safe point. */
    boolean globalOpen;
    /** Server thread only: true when land changes may apply (only for parked regions in a STOP window). */
    boolean landOpen;

    static final boolean STOP_WINDOW = windowStop();
    static final long GRACE_NS = Math.max(0L, Long.getLong(rustcore.RubyProperties.key("ruby.free.windowGrace"), 5L)) * 1_000_000L;
    static final long OWED_NS = Math.max(0L, Long.getLong(rustcore.RubyProperties.key("ruby.free.owedParkMs"), 250L)) * 1_000_000L;
    static final double STOP_SHARE = stopShare();
    private final StopBudget budget = new StopBudget(STOP_SHARE);
    static final boolean STOP_RULE = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.stopRule"), "on").trim());
    private final StopRule stopRule = new StopRule();
    private java.util.Set<Region> stopped = java.util.Set.of();
    private String fullParkWhy;
    /** Pending off-thread resource reloads; forces full-park windows until their apply finishes. */
    private static final java.util.concurrent.atomic.AtomicInteger RELOADS = new java.util.concurrent.atomic.AtomicInteger();
    private long s2Grace, s2Full, s2Stop, s2StopEmpty, s2Upgrades, s2UpgradeNanos, s2Refused, s2StopLatency, s2StopLatencyMax, s2Mid, s2MidMax, s2Owed,
        s2Deferred, s2DeferredMax, s2WindowNanos, s2Declined;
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
        if (!Double.isFinite(share)) {
            LOG.warn("[free] -Druby.free.stopBudget={} is not a percent; using 15", v);
            return 0.15;
        }
        return share;
    }

    boolean stopWindow() {
        return !stopped.isEmpty();
    }

    boolean parked(Region r) {
        return !stopped.contains(r);
    }

    boolean allParked(java.util.Collection<Region> rs) {
        if (stopped.isEmpty()) return true;
        for (Region r : rs) if (stopped.contains(r)) return false;
        return true;
    }

    void fullParkNext(String why) {
        if (fullParkWhy == null) fullParkWhy = why;
    }

    /** Returns the reason this window must full-park, or null if a safe-point STOP is allowed. */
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

    /** Upgrades a safe-point STOP window to a full park before saves or reloads so no mid-tick state is saved or mutated.
     * Skipped inside a chunk step to avoid deadlocking a stopped region that needs the held region to finish its tick. */
    public static void fullParkNow(String why) {
        Global g = current;
        if (g == null || !THREADS || Thread.currentThread() != g.thread || !g.globalOpen || g.stopped.isEmpty()) return;
        g.upgrade(why);
    }

    /** Tracks an off-thread resource reload so windows stay full-park until its apply completes. */
    public static void reloadStarted(java.util.concurrent.CompletableFuture<?> f) {
        if (f == null || f.isDone() || !THREADS) return;
        RELOADS.incrementAndGet();
        f.whenComplete((v, t) -> RELOADS.decrementAndGet());
    }

    private boolean upgradeFault;
    private boolean chunkWaitParkFault;
    private long chunkWaitsReleased, chunkWaitNanos, chunkWaitMax, chunkWaitTicks, chunkWaitReparkNanos;
    private long chunkWaitPrepNanos, chunkWaitPrepMax;

    private void upgrade(String why) {
        if (gate.inStep()) {
            s2Refused++;
            return;
        }
        long t0 = System.nanoTime();
        // Flush spawn-distance tracker updates while all regions are held so resuming regions cannot race with serve().
        for (ServerLevel level : server.getAllLevels()) FreeLevel.quietSpawnTracker(level);
        globalOpen = false;
        landOpen = false;
        boolean taken = false;
        boolean was = gate.serverWaits;
        gate.serverWaits = true;
        try {
            gate.stopToPark();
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
            throwIfFailed();
            taken = true;
        } finally {
            gate.serverWaits = was;
            // Reopen only if all regions are held; otherwise mark upgradeFault in case a caller swallows the exception.
            if (taken) {
                globalOpen = true;
                landOpen = true;
            } else {
                upgradeFault = true;
            }
        }
        stopped = java.util.Set.of();
        if (!Lockstep.on()) for (ServerLevel level : server.getAllLevels()) FreeLevel.drainPlayerTickets(level);
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.afterUpgrade();
        }
        s2Upgrades++;
        s2UpgradeNanos += System.nanoTime() - t0;
        s2ParkWhy.merge("upgraded for " + why, 1L, Long::sum);
    }
    volatile long parkAskAt;
    private long windowAsk;
    private String parkWhy;
    private long stopAsk;
    private List<Region> stoppedList;
    private volatile Throwable failure;
    private volatile String failedIn;
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> stopReasons = new java.util.concurrent.ConcurrentHashMap<>();
    private long parkNanos, longestPark, serveRuns, leafServer;
    private long parkRegionsNanos, parkLagNanos, parkServeNanos, longestServe, parkTasks;
    private long slipped;

    private long ticks, stopWaits, stopNanos, windowNanos, regionNanos, chunkNanos, longestTick;
    long savesInline, stepsInline, stepsNested, stepsQueued, stepsPolled, stepsOff, savesQueued, unitRetries, turnsParked;
    long foreignWrites;
    static final java.util.concurrent.atomic.AtomicLong TICK_MAIL = new java.util.concurrent.atomic.AtomicLong();
    private long reportGrants, reportWaits;
    long eligibleNanos, spawnChunksNanos;
    private long reportRan, reportLate;
    private final Patience patience = RegionWatchdog.ON ? new Patience(PARK_LIMIT_NS, PARK_NOTE_NS, PARK_MAX_NS) : null;
    private List<RegionData> lastLive = List.of();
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
            LOG.info("[free] global loop: mode {}{}", Free.MODE, THREADS ? " (window, steps, region ticks on region threads)" : WINDOW ? " (window, steps, region ticks in turn on the Server thread)" : "");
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

    public static boolean reportOn() {
        return WindowTimes.ON;
    }

    public static final int MARK_SERVER_PRE = WindowTimes.SERVER_PRE, MARK_FUNCTIONS = WindowTimes.FUNCTIONS, MARK_LEVEL_EVENTS = WindowTimes.LEVEL_EVENTS,
        MARK_LEVEL_TICK = WindowTimes.LEVEL_TICK, MARK_CONNECTIONS = WindowTimes.CONNECTIONS, MARK_PLAYERS = WindowTimes.PLAYERS,
        MARK_CHILDREN_REST = WindowTimes.CHILDREN_REST;

    public static void windowMark(int part) {
        WindowTimes.markIfWindow(part);
    }

    int poolSize() {
        return THREADS && scheduler != null ? scheduler.size : 0;
    }

    public enum Verdict {
        YES, NO, PENDING,
        /** Integrated server not yet opened to LAN; decision is deferred. */
        LAN
    }

    static final int ACTIVATE_AT = Integer.getInteger(rustcore.RubyProperties.key("ruby.free.activateAt"), 0);
    private static volatile boolean active;
    private static volatile String never;
    private static MinecraftServer madeFor;
    private static Verdict madeAs;
    private static volatile boolean lanWait;
    private static int lanSince = -1;
    private static final int LAN_SETTLE_TICKS = 20;

    public static boolean active() {
        return active;
    }

    /** True while free regions are active or may still activate later in this run. */
    public static boolean mayStart() {
        return never == null && !lanWait;
    }

    public static boolean threadsOn() {
        return THREADS && active;
    }

    /** True if the calling thread may mutate DistanceManager player trackers directly; outside a window in free mode they must be queued. */
    public static boolean playerTrackersFree() {
        Global g = current;
        if (g == null || !THREADS || !active || !g.regionsRun || Lockstep.on()) return true;
        return Thread.currentThread() == g.thread && g.globalOpen;
    }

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

    /** Returns whether free regions can enable now, without blocking. */
    public static Verdict verdictNow(MinecraftServer server) {
        if (never != null) return Verdict.NO;
        // Singleplayer pauses only inside IntegratedServer.tickServer; wait until published to LAN (which never pauses).
        if (!rustcore.Platform.get().dedicatedServer()) {
            Verdict lan = lanGate(server);
            if (lan != null) return lan;
        }
        java.util.List<String> sync = rustcore.region.Hooks.syncProblems();
        if (!sync.isEmpty()) return refuse("a sync hook for Fabric API state did not apply: " + String.join("; ", sync));
        return Verdict.YES;
    }

    /** Delays free regions on an integrated server until published to LAN plus a short settle window. */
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

    /** Resets per-server state for a new integrated world; refuses re-enabling if free regions already ran in this JVM. */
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

    /** Called at the end of ServerLevel construction on the Server thread to decide immediate vs deferred region setup. */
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

    public static void installedAtMade(ServerLevel level) {
        if (THREADS) ((SafeSequences) level.getRandomSequences()).rustcore$makeSafe();
        if (!active) {
            if (THREADS) safeShapes();
            active = true;
        }
    }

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

    /** Called at the start of each server tick on the Server thread to install free regions once ready, or restore vanilla objects on NO. */
    public static void activateIfReady(MinecraftServer server) {
        if (active || restored || !Free.ON || !("turn".equals(Free.MODE) || WINDOW)) return;
        if (Thread.currentThread() != server.getRunningThread()) return;
        Lockstep.decide(server);
        Verdict v = never != null ? Verdict.NO : server.getTickCount() < ACTIVATE_AT ? Verdict.PENDING : verdictNow(server);
        if (v == Verdict.NO) {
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

    private static volatile boolean restored;
    private static long madeAt;

    private static void logRegionThreads() {
        for (java.util.Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            if (!(e.getKey() instanceof RegionThread)) continue;
            StringBuilder b = new StringBuilder("[free] park timeout: ").append(e.getKey().getName()).append(" (").append(e.getKey().getState()).append(')');
            for (StackTraceElement el : e.getValue()) b.append("\n\tat ").append(el);
            LOG.error(b.toString());
        }
    }

    /** Entry point replacing tickServer in runServer. */
    public void tick(MinecraftServer server, BooleanSupplier haveTime) {
        if (THREADS) {
            tickFree(server, haveTime);
            return;
        }
        long t0 = System.nanoTime();
        gate.wantStop();
        gate.serverWaits = true;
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
        // Include region and chunk phases in vanilla's tick-time average and keep watchdog next-tick time bounded.
        ((ServerTimes) server).rustcore$addTickTime(t4 - t2);
        ticks++;
        ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
        stopNanos += t1 - t0;
        windowNanos += t2 - t1;
        regionNanos += t3 - t2;
        chunkNanos += t4 - t3;
        longestTick = Math.max(longestTick, t4 - t0);
        if (Free.REPORT > 0 && server.getTickCount() % Free.REPORT == 0) report();
        RegionReport.window(server);
    }

    /** Runs one global free-mode tick: park or STOP regions, run the server window, then run the chunk part. */
    private void tickFree(MinecraftServer server, BooleanSupplier haveTime) {
        if (scheduler == null) {
            // Drain pre-start server tasks once before region threads start.
            looping = true;
            int old = WindowQueue.drainServer(server);
            if (old > 0) LOG.info("[free] region startup: {} tasks queued for the server before the start ran first", old);
            scheduler = new Scheduler(this, POOL);
            regionsRun = true;
            LOG.info("[free] region startup: {} region threads; window queue {} ms", POOL, QUEUE_BUDGET_NS / 1_000_000L);
            Isolate.announce();
        }
        throwIfFailed();
        long t0 = System.nanoTime();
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
                    LockSupport.parkNanos(this, 50_000L);
                }
            }
            boolean all = false;
            Patience pat = patience;
            if (pat != null) pat.begin(progress(), t0);
            boolean noted = false;
            gate.lastParkAt = 0;
            if (RegionReport.ON && !Lockstep.on()) parkAskAt = t0;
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
                                if (!declinedNow) {
                                    declinedNow = true;
                                    s2Declined++;
                                }
                            } else if (budget.allows(now)) {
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
                    Patience.Verdict v = pat.check(progress(), now);
                    if (v == Patience.Verdict.STALLED) {
                        logRegionThreads();
                        throw new IllegalStateException(String.format(java.util.Locale.ROOT, "[free] regions did not park in %.0f s: %s; %s",
                            pat.waited(now) / 1e9, pat.capped() ? "still working, but past -Druby.free.parkMaxMs" : String.format(java.util.Locale.ROOT,
                                "no progress for %.0f s (-Druby.free.parkLimitMs)", pat.idle(now) / 1e9), gate.waits()));
                    }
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
                // Withdraw an untaken STOP on exception so regions are not left held at safe points.
                if (stopAsk != 0 && stoppedList == null) gate.cancelWindowStop();
            }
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
        long lp = gate.lastParkAt;
        long regionsDone = lp > t0 ? Math.min(lp, t1) : t0;
        parkRegionsNanos += regionsDone - t0;
        parkLagNanos += t1 - regionsDone;
        int midTick = stoppedList == null ? 0 : stoppedList.size();
        stopped = midTick == 0 ? java.util.Set.of() : java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        if (midTick > 0) stopped.addAll(stoppedList);
        if (midTick == 0) fullParkWhy = null;
        stage2Count(t0, t1, midTick);
        List<Region> owed = List.of();
        globalOpen = true;
        landOpen = true;
        try {
            if (Isolate.ON) {
                if (stopWindow()) Isolate.windowStopped(this);
                else Isolate.window(this);
            }
            if (WindowTimes.ON) WindowTimes.mark(WindowTimes.ISOLATE);
            for (ServerLevel level : server.getAllLevels()) {
                FreeLevel fl = FreeLevel.of(level);
                if (fl != null) fl.windowBegin();
                else FreeLevel.drainPlayerTickets(level);
            }
            // Drain any tasks that reached vanilla's server queue before running the window queue.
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
            checkChunkWaitPark();
            if (WindowTimes.ON) WindowTimes.mark(WindowTimes.QUEUE);
            server.tickServer(haveTime);
            AutosaveSpread.end();
            if (stopped.isEmpty()) AutosaveSpread.data(server);
            if (upgradeFault) {
                upgradeFault = false;
                throwIfFailed();
                throw new IllegalStateException("[free] regions stopped mid-tick did not reach their tick end for a save or reload in this window");
            }
            if (WindowTimes.ON) WindowTimes.mark(WindowTimes.SERVER_POST);
            if (Lockstep.on()) {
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
                if (WindowTimes.ON) WindowTimes.mark(WindowTimes.PUBLISH);
                RegionReport.window(server);
                if (WindowTimes.ON) WindowTimes.mark(WindowTimes.REPORT);
                lastLive = live;
                scheduler.publish(live);
                if (WindowTimes.ON) WindowTimes.mark(WindowTimes.PUBLISH);
                owed = owedParks();
                // Quiet every level's spawn-distance tracker last before releasing regions.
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
        // Defer step retries during the chunk part so Gate refuses item yields while a step holds a region back.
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
        ((ServerTimes) server).rustcore$addTickTime(t3 - t2);
        ticks++;
        ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
        stopNanos += t1 - t0;
        parkNanos += t1 - t0;
        longestPark = Math.max(longestPark, t1 - t0);
        windowNanos += t2 - t1;
        chunkNanos += t3 - t2;
        longestTick = Math.max(longestTick, t3 - t0);
        if (Free.REPORT > 0 && server.getTickCount() % Free.REPORT == 0) report();
    }

    /** Temporarily closes a full window so regions can tick while waiting for land, then reparks them. */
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

    /** Returns null only if full-park rules allow unrelated regions to run during a chunk wait. */
    Why chunkWaitBlock() {
        if (!THREADS || !looping || !regionsRun) return Why.mode;
        if (!globalOpen) return Why.windowClosed;
        if (!landOpen) return Why.landClosed;
        if (stopWindow()) return Why.stoppedMidTick;
        if (!gate.holdsAll()) return Why.notFullyParked;
        if (gate.inStep()) return Why.inStep;
        if (gate.holdsStop(gate.server)) return Why.stopHeld;
        if (Lockstep.on() || scheduler.lockstep) return Why.lockstep;
        if (rustcore.region.FreeCells.ON) return Why.cells;
        if (Carpet.SPAWN_TRACKING) return Why.carpet;
        if (RELOADS.get() != 0) return Why.reload;
        if (Isolate.hasPending()) return Why.isolate;
        return chunkWaitParkFault ? Why.previousParkFault : null;
    }

    void checkChunkWaitPark() {
        if (chunkWaitParkFault) throw new IllegalStateException("[free] a chunk wait lost the full window park");
    }

    boolean otherChunkWaitRegion(java.util.Set<Region> keep) {
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null)
                for (Region r : fl.land.regions())
                    if (!r.retired() && !r.frozen() && !keep.contains(r)) return true;
        }
        return false;
    }

    /** Selective park for a suspended movement; LandWait's full-window path is unchanged. */
    boolean pauseChunkWait(BooleanSupplier ready, ChunkWait.Release request) {
        ChunkWait.count(Why.pauseEntered);
        if (ready.getAsBoolean()) {
            ChunkWait.count(Why.readyBeforePrep);
            return false;
        }
        Why blocked = chunkWaitBlock();
        if (blocked != null) {
            ChunkWait.MISS[1]++;
            ChunkWait.count(Why.blockedBeforePrep);
            ChunkWait.count(blocked);
            return false;
        }
        var keepNow = request.keep();
        // lastLive describes the previous publication, not necessarily the land after today's ticket work.
        // Use fresh ownership to decide, then verify again after windowEnd reconciles the chunk lists.
        if (!otherChunkWaitRegion(keepNow)) {
            ChunkWait.MISS[4]++;
            ChunkWait.count(Why.noOtherLive);
            return false;
        }
        if (!ChunkWait.Release.canRelease(lastLive, keepNow)) ChunkWait.count(Why.staleLastLive);
        long prepStart = System.nanoTime();
        ChunkWait.count(Why.prepStarted);
        List<RegionData> live = new java.util.ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl == null) continue;
            fl.windowEnd();
            fl.random.takeOver();
        }
        // Rebuild the candidates after all dimensions have reconciled land.
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl == null) continue;
            List<Region> rs = fl.land.regions();
            fl.random.sole = rs.size() == 1;
            for (Region r : rs) live.add((RegionData) r.game);
        }
        java.util.Set<Region> keep = request.keep();
        long prep = System.nanoTime() - prepStart;
        chunkWaitPrepNanos += prep;
        chunkWaitPrepMax = Math.max(chunkWaitPrepMax, prep);
        if (ready.getAsBoolean()) {
            ChunkWait.count(Why.readyAfterPrep);
            return false;
        }
        blocked = chunkWaitBlock();
        if (blocked != null) {
            ChunkWait.MISS[1]++;
            ChunkWait.count(Why.blockedAfterPrep);
            ChunkWait.count(blocked);
            return false;
        }
        if (!ChunkWait.Release.canRelease(live, keep)) {
            ChunkWait.MISS[4]++;
            ChunkWait.count(Why.noOtherAfterPrep);
            return false;
        }
        long now = System.nanoTime();
        for (RegionData d : live) {
            if (d.upkeepAt == 0)
                d.random.setSeed(RandomState.regionSeed(d.fl.random.levelSeed(), server.getTickCount(), d.region.id));
            d.upkeepAt = now;
        }
        lastLive = live;
        scheduler.publish(live);
        for (ServerLevel level : server.getAllLevels()) FreeLevel.quietSpawnTracker(level);
        // 1.20.2+ can hold outgoing packets until the vanilla tick ends. Resume only previously held
        // connections during M's release, and restore their exact listener state after full repark.
        var flushHeld = new java.util.ArrayList<net.minecraft.server.network.ServerGamePacketListenerImpl>();
        try {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                var connection = player.connection;
                if (connection == null || !((rustcore.mixin.free.FlushAccess) connection).rustcore$flushHeld()) continue;
                flushHeld.add(connection);
                connection.resumeFlushing();
            }
            runChunkWait(ready, keep);
        } finally {
            for (var connection : flushHeld) connection.suspendFlushing();
        }
        throwIfFailed();
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.windowBegin();
            else FreeLevel.drainPlayerTickets(level);
        }
        return true;
    }

    private void runChunkWait(BooleanSupplier ready, java.util.Set<Region> keep) {
        long t0 = System.nanoTime();
        long regionTicks0 = gate.endedTicks();
        if (WindowTimes.ON) WindowTimes.end(t0);
        globalOpen = false;
        landOpen = false;
        chunkWaitParkFault = true;
        try {
            gate.releaseForChunkWait(keep);
            chunkWaitsReleased++;
            ChunkWait.count(Why.gateReleased);
        } catch (RuntimeException | Error e) {
            ChunkWait.count(Why.gateReleaseFault);
            throw e;
        }
        boolean wasWaiting = gate.serverWaits;
        gate.serverWaits = true;
        try {
            scheduler.windowEnded(t0);
            scheduler.wake();
            while (!ready.getAsBoolean()) {
                int polled = steps.poll(gate, null);
                stepsPolled += polled;
                boolean any = polled > 0;
                // This is the ordinary inter-window chunk pump, not MinecraftServer.pollTask. WindowQueue does
                // not run here. ChunkMap owner steps and the player-ticket deferrals remain in force.
                for (ServerLevel level : server.getAllLevels()) {
                    if (ready.getAsBoolean()) break;
                    if (level.getChunkSource().pollTask()) {
                        serveRuns++;
                        any = true;
                    }
                }
                throwIfFailed();
                if (!any && !ready.getAsBoolean()) LockSupport.parkNanos(this, 100_000L);
            }
        } finally {
            // Do not let the suspended move or the next packet run before all regions are parked again.
            long p0 = System.nanoTime();
            try {
                long waited = p0 - t0;
                chunkWaitNanos += waited;
                chunkWaitMax = Math.max(chunkWaitMax, waited);
                gate.reparkAfterChunkWait();
                boolean notedChunkPark = false;
                while (!gate.tryTakeAll()) {
                    if (!notedChunkPark) {
                        notedChunkPark = true;
                        ChunkWait.count(Why.reparkWaiting);
                    }
                    if (serveInPark(true)) break;
                    if (System.nanoTime() - p0 > STOP_LIMIT_NS) {
                        ChunkWait.count(Why.reparkTimeout);
                        logRegionThreads();
                        throw new IllegalStateException("[free] regions did not park in 60 s after a movement chunk wait: " + gate.waits());
                    }
                    LockSupport.parkNanos(this, WAIT_PARK_NS);
                }
                globalOpen = true;
                landOpen = true;
                ChunkWait.count(Why.reparked);
                chunkWaitParkFault = false;
                ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
                if (WindowTimes.ON) WindowTimes.begin(System.nanoTime());
            } catch (RuntimeException | Error e) {
                if (chunkWaitParkFault) ChunkWait.count(Why.reparkFault);
                throw e;
            } finally {
                gate.serverWaits = wasWaiting;
                // Tick tails reparked after the release still count as work enabled by it.
                chunkWaitTicks += gate.endedTicks() - regionTicks0;
                chunkWaitReparkNanos += System.nanoTime() - p0;
            }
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
            // Do not reseed a region stopped mid-tick; reseed at its next parked window.
            if (parked(r)) {
                d.random.setSeed(RandomState.regionSeed(seed, tick, r.id));
                d.upkeepAt = now;
            }
            live.add(d);
        }
    }

    /** Returns mid-tick stopped regions that must park before the next window (land blockers or overdue upkeep). */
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

    String stage2Report() {
        long now = System.nanoTime();
        double secs = Math.max(1e-9, (now - s2Since) / 1e9);
        long windows = s2Grace + s2Full + s2Stop;
        long st = Math.max(1, s2Stop);
        StringBuilder b = new StringBuilder(String.format(java.util.Locale.ROOT,
            "[report] window STOP (-Druby.free.window=%s, grace %d ms, budget %.0f%%, owed park %d ms): %d windows over %.0f s = %.1f Hz global tick; "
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
            // Never request parking before all permits are spent; a worker may need a server chunk step while holding a STOP.
            round.awaitLevel(gate, scheduler::lockstepDone, () -> {
                // In lockstep, only poll chunk sources for explicit waiters or after a one-tick backstop to match vanilla timing.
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

    private final long[] repWait = new long[Gate.Kind.values().length], repWaitServer = new long[Gate.Kind.values().length];
    private long repStepRuns, repStepNanos, repWaitAt;
    private final long[] repOwn = new long[5];
    private long repLanes, repOverlaps, repSLT, repSLW, repSLN, repSLP, repShortRel, repShortYield;
    private long repCreateLanes, repCreateCalls, repCreateOverlaps;
    private final java.util.Map<String, Long> repLaneWait = new java.util.HashMap<>();

    private final java.util.Map<String, Long> repModLane = new java.util.HashMap<>();
    private long repScoped;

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
        LOG.info(String.format(java.util.Locale.ROOT, "[free] waits over %.1f s, all region threads:%s; Server thread chunk steps %d, %.0f ms in their bodies",
            secs, b.length() == 0 ? " none" : b.toString(), runs, sn / 1e6));
    }

    private long progress() {
        // Count only chunk steps and pending-park regions so already-parked regions cannot mask a hang.
        long s = stepsPolled;
        for (RegionData d : lastLive) if (gate.parkPending(d.region)) s += RegionWatchdog.stepsOf(d);
        return s;
    }

    void serveSteps() {
        stepsPolled += steps.poll(gate, null);
    }

    private void serve() {
        stepsPolled += steps.poll(gate, null);
        for (ServerLevel level : server.getAllLevels()) {
            for (int i = 0; i < 64 && level.getChunkSource().pollTask(); i++) serveRuns++;
        }
    }

    private static final boolean PARK_SERVE_ONE = !"batch".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.parkServe"), "one"));

    /** Serves single chunk tasks while regions park, checking after each task so the window opens promptly. */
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

    /** Serves single chunk tasks while waiting for a window STOP, returning true once all regions reach a safe point or tick end. */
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

    /** Records a pool-thread region failure so the Server thread crashes the server with it. */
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

    /** Stops the region pool and drains remaining window tasks on server shutdown (idempotent). */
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
            giveBackRandoms();
            gate.releaseWindow();
            ended = scheduler.join(5_000);
        } else {
            // Only hand random states back to levels if all pool threads have actually stopped.
            gate.releaseServer();
            ended = scheduler.join(5_000);
            if (ended) giveBackRandoms();
            else LOG.error("[free] region threads still run after the stop timeout; their random sources are not given back to the levels");
        }
        scheduler.finishWatchdog();
        if (!ended) haltIfStuck();
        int left = queue.size();
        if (ended) {
            // Pool threads have stopped; drain tick mailboxes before levels save.
            regionsRun = false;
            for (ServerLevel level : server.getAllLevels()) {
                FreeLevel fl = FreeLevel.of(level);
                if (fl != null) RegionTicks.drainAll(fl);
            }
        }
        if (ended) queue.run(server, Long.MAX_VALUE / 4, false);
        else LOG.warn("[free] {} queued window tasks are not run at stop: region threads still run", left);
        LOG.info("[free] stopped: pool threads ended {}, {} queued tasks run at stop", ended, ended ? left : 0);
    }

    private void giveBackRandoms() {
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.random.giveBack();
        }
    }

    static final long STOP_HALT_MS = Long.getLong(rustcore.RubyProperties.key("ruby.free.stopHaltMs"), 90_000L);

    /** Logs Server stacks and halts a dedicated server if shutdown hangs after region threads failed to stop. */
    private static void haltIfStuck() {
        if (STOP_HALT_MS <= 0) return;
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

    /** Routes free-mode server tasks to the window queue; leaves lockstep on vanilla polling outside a batch. */
    public static boolean tellWindow(Object loop, Runnable task) {
        Global g = current;
        if (g == null || !g.looping || loop != g.server || Lockstep.on()) return false;
        g.queue.add(task);
        return true;
    }

    /** Hook at BlockableEventLoop.pollTask: returns -1 to run vanilla, or 0/1 to run only window-queued tasks while globalOpen. */
    public static int pollWindow(Object loop) {
        Global g = current;
        if (g == null || !g.looping || loop != g.server) return -1;
        if (Lockstep.on()) return g.inBatch || Thread.currentThread() != g.thread ? 0 : -1;
        if (!g.globalOpen || Thread.currentThread() != g.thread) return 0;
        return g.queue.runNext(g.server) ? 1 : 0;
    }

    public static boolean loopsHere(Object loop, Runnable task) {
        Global g = current;
        return g != null && g.looping && loop == g.server && Threads.taskLoops(task);
    }

    public static boolean poiHere(Object loop, Runnable task) {
        Global g = current;
        // Allow only ServerLevel lambdas under LEAF; other tasks from onBlockStateChange keep the STOP.
        return g != null && g.looping && loop == g.server && Threads.poiHere() && task.getClass().getNestHost() == net.minecraft.server.level.ServerLevel.class;
    }

    /** Runs blocking server submissions inline on a region thread under STOP so callers cannot deadlock waiting for a window. */
    public static int runHere(Object loop) {
        Global g = current;
        if (g == null || !g.looping || loop != g.server) return 0;
        return Threads.stopAllForTask();
    }

    public static void endHere(int here) {
        Threads.endTask(here);
    }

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
            LOG.info(String.format(java.util.Locale.ROOT, "[free] region timing: %s; window park %.2f ms/tick (longest %.1f ms), served %d chunk tasks; region chunk waits %d, enters %d, stops %d (%s), local commands %d, command blocks in the window %d (%d kept), LEAF leaks %d+%d; queue %d waiting, %d late to the server queue; long waits for the park %d (longest %.1f s); failed %s",
                scheduler.report(), parkNanos / 1e6 / n, longestPark / 1e6, serveRuns, chunkWaits, enters, stops, b.toString().trim(), LocalCommands.local.getAndSet(0), LocalCommands.windowed.getAndSet(0), LocalCommands.kept.getAndSet(0), leaks, leafServer, queue.size(), slipped + queue.slipped, longParks, longestLongPark / 1e9, failure != null));
            longParks = longestLongPark = 0;
            LOG.info(String.format(java.util.Locale.ROOT, "[free] park split, per global tick: regions still ticking %.2f ms, all parked and waiting for the Server thread %.2f ms; serve in the park %.2f ms (longest call %.1f ms, %d chunk tasks, mode %s); window %.2f ms, chunk part %.2f ms",
                parkRegionsNanos / 1e6 / n, parkLagNanos / 1e6 / n, parkServeNanos / 1e6 / n, longestServe / 1e6, parkTasks, PARK_SERVE_ONE ? "one" : "batch", windowNanos / 1e6 / n, chunkNanos / 1e6 / n));
            parkRegionsNanos = parkLagNanos = parkServeNanos = longestServe = parkTasks = 0;
            waitReport();
            if (rustcore.mods.RailIndex.queries.get() + rustcore.mods.WireIndex.nets.get() > 0)
                LOG.info("[free] mod indexes: rail queries {}, nodes given {} of {}, missed {}; wire networks ticked {} of {}, missed {}", rustcore.mods.RailIndex.queries.getAndSet(0),
                    rustcore.mods.RailIndex.given.getAndSet(0), rustcore.mods.RailIndex.walked.getAndSet(0), rustcore.mods.RailIndex.missed,
                    rustcore.mods.WireIndex.ticked.getAndSet(0), rustcore.mods.WireIndex.nets.getAndSet(0), rustcore.mods.WireIndex.missed);
            if (LandWait.waits > 0) LOG.info("[free] teleports that waited for land while the regions went on: {}, longest {} ms", LandWait.waits, LandWait.longest / 1_000_000L);
            if (ChunkWait.enabled()) LOG.info(String.format(java.util.Locale.ROOT,
                "[free] movement chunk wait: released=%d total_ms=%.3f max_ms=%.3f other_region_ticks=%d repark_ms=%.3f prep_ms=%.3f prep_max_ms=%.3f; not released:%s",
                chunkWaitsReleased, chunkWaitNanos / 1e6, chunkWaitMax / 1e6, chunkWaitTicks, chunkWaitReparkNanos / 1e6,
                chunkWaitPrepNanos / 1e6, chunkWaitPrepMax / 1e6, ChunkWait.misses()));
            chunkWaitsReleased = chunkWaitNanos = chunkWaitMax = chunkWaitTicks = chunkWaitReparkNanos =
                chunkWaitPrepNanos = chunkWaitPrepMax = 0;
            if (rustcore.mods.LeafWait.waited.get() > 0) LOG.info("[free] leaves waiting for their land: {} aside, {} back", rustcore.mods.LeafWait.waited, rustcore.mods.LeafWait.back);
            long wrong = HolderCache.wrong();
            LOG.info(String.format(java.util.Locale.ROOT, "[free] calls, per global tick, all regions summed: chunk lookups %.1f (holder cache hits %.1f, wrong %d new, %d total), LEAF outer %.1f nested %.1f (holder cache %s, LEAF depth %s, region-ticks.csv %d columns)",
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

    boolean beginTurn(Region r) {
        if (gate.beginTick(turn, r)) return true;
        turnsParked++;
        return false;
    }

    void endTurn() {
        gate.endTick(turn);
    }

    /** Runs one unit on the Server thread in window mode, polling competing steps first to avoid self-deadlock. */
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

    /** True if the calling thread may write region r's tick maps directly instead of posting to its mailbox. */
    public static boolean mayWrite(Region r) {
        Global g = current;
        if (g == null || !THREADS) return true;
        if (Thread.currentThread() == g.thread) return !g.regionsRun || g.globalOpen || g.gate.serverHoldsUnlocked(r, g.turn);
        return !g.regionsRun;
    }

    public static boolean stepOnServer() {
        Global g = current;
        return g != null && THREADS && Thread.currentThread() == g.thread && g.regionsRun && !g.globalOpen && !Lockstep.on();
    }

    static void tickMailed(String site) {
        TICK_MAIL.incrementAndGet();
        logSite(MAIL_SITES, site, null, false);
    }

    private static final java.util.Set<String> FOREIGN_SITES = java.util.concurrent.ConcurrentHashMap.newKeySet(), MAIL_SITES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final int SITE_LOGS = 32;
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger> SITE_WALKS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_SITE_WALKS = 64;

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

    /** Diagnostic: logs and counts Server-thread block writes into an unheld region outside the window. */
    public static void checkServerWrite(Region target, String site) {
        Global g = current;
        if (g == null || !THREADS || target == null || Thread.currentThread() != g.thread || !g.regionsRun || g.globalOpen) return;
        if (g.gate.serverHoldsUnlocked(target, g.turn)) return;
        g.foreignWrites++;
        if (RegionReport.ON) g.foreignSite(site, false);
        logSite(FOREIGN_SITES, site, target, true);
    }

    private void windowWrite(Object level, int blockX, int blockZ, String site) {
        long ask = windowAsk;
        if (ask == 0 || Lockstep.on()) return;
        FreeLevel fl = FreeLevel.of(level);
        if (fl == null) return;
        RegionData d = fl.zoneAt(blockX, blockZ);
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

    String foreignSitesReport() {
        if (foreignBySite.isEmpty() && foreignOther == 0) return null;
        StringBuilder b = new StringBuilder(String.format(java.util.Locale.ROOT,
            "[report] server foreign writes %d (outside the window); window writes into regions mid-tick at the grace (window shadow) %d; at %d sites%s; top:",
            foreignCounted, windowMidTick, foreignBySite.size(), foreignOther > 0 ? " (+" + foreignOther + " at further sites)" : ""));
        foreignBySite.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0])).limit(8)
            .forEach(e -> b.append("\n[report]   ").append(e.getValue()[0]).append(" x ").append(e.getKey()));
        foreignBySite.clear();
        foreignOther = windowMidTick = foreignCounted = 0;
        return b.toString();
    }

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

    /** Wraps an async chunk executor so tasks run as section-owned steps when free regions are active at execution time. */
    public static Executor wrap(ServerLevel level, ChunkPos pos, Executor ex) {
        if (!WINDOW || never != null) return ex;
        return new StepExecutor(level, FreeLevel.sectionOfChunk(pos.x, pos.z), pos.toLong(), ex, null);
    }

    /** Owns the accessible future's completion only while the chunk pump overlaps live regions. */
    public static Executor wrapChunkWaitAccessible(ServerLevel level, ChunkPos pos, Executor executor) {
        if (!ChunkWait.enabled() || never != null) return executor;
        return body -> executor.execute(() -> {
            Global g = current;
            FreeLevel fl = g != null && ChunkWait.overlapping(g) ? FreeLevel.of(level) : null;
            if (fl == null) body.run();
            else g.runAsStep(fl, FreeLevel.sectionOfChunk(pos.x, pos.z), pos.toLong(), body);
        });
    }

    /** Like wrap, also carrying step ownership across ModernFix's surrogate future onto ChunkMap's main-thread executor. */
    public static Executor wrapCarrying(ServerLevel level, ChunkPos pos, Executor ex, Executor main) {
        Executor w = wrap(level, pos, ex);
        return w instanceof StepExecutor s && Surrogate.ON ? s.carrying(main) : w;
    }

    private static final class Surrogate {
        static final boolean ON = java.util.Arrays.stream(net.minecraft.server.level.ChunkMap.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().endsWith("createSurrogateFuture"));
    }

    private record Carry(ServerLevel level, long s, long c, Executor to) {}
    private static final ThreadLocal<Carry> CARRY = new ThreadLocal<>();

    public static Runnable carried(Object loop, Runnable task) {
        Carry k = CARRY.get();
        if (k == null || k.to != loop) return task;
        return () -> {
            Global g = current;
            FreeLevel fl = g != null ? FreeLevel.of(k.level) : null;
            if (fl == null) task.run();
            else g.runAsStep(fl, k.s, k.c, task);
        };
    }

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

    /** Runs or queues a synchronous chunk operation as a step if the Server thread does not already own the section. */
    public static boolean asStep(ServerLevel level, int cx, int cz, Runnable again) {
        FreeLevel fl = windowLevel(level);
        if (fl == null) return false;
        Global g = current;
        long s = FreeLevel.sectionOfChunk(cx, cz);
        if (g.serverUses(fl.land.owner(s))) return false;
        g.runAsStep(fl, s, ChunkPos.asLong(cx, cz), again);
        return true;
    }

    /** Runs or queues an unsaved ChunkMap.save as a step; returns null to let vanilla save directly. */
    public static Boolean saveStep(ServerLevel level, ChunkAccess chunk, BooleanSupplier again, boolean scan) {
        // Clean chunks only flush POI (LEAF data), so skip step wrapping.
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
        // Match vanilla: return true for queued LEVELCHUNK scans so cooldown applies.
        return scan && chunk.getStatus().getChunkType() == net.minecraft.world.level.chunk.ChunkStatus.ChunkType.LEVELCHUNK;
    }

    public static boolean pollSteps() {
        Global g = current;
        if (!WINDOW || g == null || Thread.currentThread() != g.thread) return false;
        int n = g.steps.poll(g.gate, g.turn);
        g.stepsPolled += n;
        return n > 0;
    }
}
