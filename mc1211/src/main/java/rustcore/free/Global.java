package rustcore.free;

import net.minecraft.util.profiling.Profiler;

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
import rustcore.free.ChunkWait.Why;

/**
 * The Server thread's loop. One global tick stops all regions at a safe point, runs the window (queue, then the original tickServer
 * with only the global parts of each level), releases the regions so they tick, and then runs the chunk part without a stop.
 *
 * <p>Chunk work that touches land runs as a step that enters the owner region of its section, or is queued until it can.
 */
public final class Global implements Units {
    static final Logger LOG = LogUtils.getLogger();
    /** True when region ticks run concurrently on pool threads (mode free). */
    public static final boolean THREADS = Free.ON && "free".equals(Free.MODE);
    /** True when using the global window loop (mode window or free). */
    public static final boolean WINDOW = Free.ON && ("window".equals(Free.MODE) || THREADS);
    static final int POOL = Math.max(1, Integer.getInteger(rustcore.RubyProperties.key("ruby.free.threads"), 14));
    private static final long QUEUE_BUDGET_NS = Long.getLong(rustcore.RubyProperties.key("ruby.free.queueMs"), 10L) * 1_000_000L;
    /** Timeout before an ungranted STOP fails the server in window mode. */
    private static final long STOP_LIMIT_NS = 60_000_000_000L;
    /** Max park duration in Server-thread wait loops; waiters unpark on gate, step, chunk, or failure signals. */
    private static final long WAIT_PARK_NS = 1_000_000L;
    /** Park wait timeout without progress (-Druby.free.parkLimitMs); falls back to STOP_LIMIT_NS if watchdog is off. */
    private static final long PARK_LIMIT_NS = Math.max(1L, Long.getLong(rustcore.RubyProperties.key("ruby.free.parkLimitMs"), 60_000L)) * 1_000_000L;
    /** Hard cap on waiting for regions to park even with progress (-Druby.free.parkMaxMs; 0 = unlimited). */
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
    /** True while the free-mode Server loop is active; server tasks route to the window queue. */
    volatile boolean looping;
    /** True while region threads are live; non-owning threads must route tick writes via mailboxes. */
    volatile boolean regionsRun;
    /** Server thread only: true inside the global window while all regions are held; land changes apply only then. */
    boolean windowOpen;
    private final java.util.concurrent.atomic.AtomicInteger chunkWaitReloads = new java.util.concurrent.atomic.AtomicInteger();
    private boolean chunkWaitParkFault;
    private long chunkWaitsReleased, chunkWaitNanos, chunkWaitMax, chunkWaitTicks, chunkWaitReparkNanos;
    private long chunkWaitPrepNanos, chunkWaitPrepMax;
    private boolean packetsDue;

    /** Leave the original FIFO intact. Only independent workers run between server ticks. */
    public static boolean deferPackets(MinecraftServer server) {
        Global g = current;
        if (g == null || g.server != server || !g.looping || g.windowOpen || Lockstep.on()) return false;
        g.packetsDue = true;
        return true;
    }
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

    /** True when region threads are active; thread-only hooks check this rather than THREADS alone. */
    public static boolean threadsOn() {
        return THREADS && active;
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

    /** Returns whether free regions may run right now without blocking; NO is permanent for this run, LAN defers until published. */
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
                rustcore.Platform.get().name().equals("fabric") ? "Fabric" : "NeoForge", why);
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
        if (v == Verdict.YES) LOG.info("[free] {}: the verdict is known, the levels get regions as they are made", level.dimension().identifier());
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

    /** Instead of tickServer in processPacketsAndTick. */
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
            int beforeTick = server.getTickCount();
            server.tickServer(haveTime);
            if (server.getTickCount() == beforeTick) return;
        } finally {
            gate.releaseServer();
        }
        long t2 = System.nanoTime();
        ProfilerFiller p = Profiler.get();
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

    /** Global tick in free mode: park region threads, run the window with all regions held, then release and run chunk work. */
    private void tickFree(MinecraftServer server, BooleanSupplier haveTime) {
        if (scheduler == null) {
            // Drain tasks queued before the loop started before launching region threads, preserving vanilla order.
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
            while (true) {
                if (!all) all = gate.windowPark(false);
                if (all && gate.tryTakeAll()) break;
                stopWaits++;
                long s0 = System.nanoTime();
                boolean taken;
                if (PARK_SERVE_ONE) {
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
                    // Slow regions making progress are waited for; only lack of progress triggers a hang.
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
            // A failing region may have parked last; abort before opening the window if a failure is recorded.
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
        long lp = gate.lastParkAt;
        long regionsDone = lp > t0 ? Math.min(lp, t1) : t0;
        parkRegionsNanos += regionsDone - t0;
        parkLagNanos += t1 - regionsDone;
        windowOpen = true;
        try {
            if (Isolate.ON) Isolate.window(this);
            for (ServerLevel level : server.getAllLevels()) {
                FreeLevel fl = FreeLevel.of(level);
                if (fl != null) fl.windowBegin();
            }
            // Drain any tasks that reached vanilla's server queue before running the window queue.
            slipped += WindowQueue.drainServer(server);
            if (!Lockstep.on()) {
                LandWait.queue(true);
                try {
                    if (packetsDue) {
                        packetsDue = false;
                        ProfilerFiller profiler = Profiler.get();
                        profiler.push("scheduledPacketProcessing");
                        try {
                            server.packetProcessor().processQueuedPackets();
                        } finally {
                            profiler.pop();
                        }
                    }
                    queue.run(server, QUEUE_BUDGET_NS, true);
                } finally {
                    LandWait.queue(false);
                }
            } else {
                round.begin();
                lastLive = new java.util.ArrayList<>();
            }
            checkChunkWaitPark();
            int beforeTick = server.getTickCount();
            server.tickServer(haveTime);
            if (server.getTickCount() == beforeTick) {
                // Empty-server pause ticks only connections. Rebase deadlines when play resumes.
                for (RegionData d : lastLive) d.known = false;
                lastLive = List.of();
                scheduler.publish(lastLive);
                return;
            }
            if (!Lockstep.on() && gate.holdsAll()) AutosaveSpread.data(server);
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
                RegionReport.window(server);
                lastLive = live;
                scheduler.publish(live);
            }
        } finally {
            windowOpen = false;
            gate.releaseWindow();
            scheduler.windowEnded(System.nanoTime());
            scheduler.wake();
        }
        long t2 = System.nanoTime();
        ProfilerFiller p = Profiler.get();
        p.push("rustcore-chunks");
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null && !Lockstep.on()) fl.chunkPartFree(haveTime);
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
                live.add(d);
            }
        }
        lastLive = live;
        scheduler.publish(live);
        long t0 = System.nanoTime();
        windowOpen = false;
        gate.releaseWindow();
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
            windowOpen = true;
            ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
        }
        throwIfFailed();
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.windowBegin();
        }
    }

    /** Guards for the movement chunk wait only. */
    Why chunkWaitBlock() {
        if (!THREADS || !looping || !regionsRun || scheduler == null) return Why.mode;
        if (!windowOpen) return Why.windowClosed;
        if (!gate.holdsAll()) return Why.notFullyParked;
        if (gate.inStep()) return Why.inStep;
        if (gate.holdsStop(gate.server)) return Why.stopHeld;
        if (Lockstep.on() || scheduler.lockstep) return Why.lockstep;
        if (rustcore.region.FreeCells.ON) return Why.cells;
        if (Carpet.SPAWN_TRACKING) return Why.carpet;
        if (chunkWaitReloads.get() != 0) return Why.reload;
        if (failure != null || Isolate.hasPending()) return Why.isolate;
        return chunkWaitParkFault ? Why.previousParkFault : null;
    }

    public void checkChunkWaitPark() {
        if (Thread.currentThread() == thread && chunkWaitParkFault)
            throw new IllegalStateException("[free] a chunk wait lost the full window park");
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

    /** Track the asynchronous reload through its final apply, and also the synchronous server-thread wait. */
    public static java.util.concurrent.CompletableFuture<Void> chunkWaitReload(
            MinecraftServer self, java.util.function.Supplier<java.util.concurrent.CompletableFuture<Void>> reload) {
        Global g = ChunkWait.active() ? current : null;
        if (g == null || g.server != self) return reload.get();
        g.chunkWaitReloads.incrementAndGet();
        boolean handingOff = false;
        try {
            var future = reload.get();
            future.whenComplete((ignored, failure) -> g.chunkWaitReloads.decrementAndGet());
            handingOff = true;
            return future;
        } finally {
            if (!handingOff) g.chunkWaitReloads.decrementAndGet();
        }
    }

    /**
     * Movement chunk wait only: pump chunk work while the original future is pending, keep movement and wait-related land held,
     * then recover the entire window before control returns to the original packet.
     */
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
        if (!otherChunkWaitRegion(keepNow)) {
            ChunkWait.MISS[4]++;
            ChunkWait.count(Why.noOtherLive);
            return false;
        }
        if (!ChunkWait.Release.canRelease(lastLive, keepNow)) ChunkWait.count(Why.staleLastLive);
        long prepStart = System.nanoTime();
        ChunkWait.count(Why.prepStarted);

        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl == null) continue;
            fl.windowEnd();
            fl.random.takeOver();
        }
        // Re-read current owners after all level maintenance; a later level can also change land.
        List<RegionData> live = new java.util.ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl == null) continue;
            List<Region> rs = fl.land.regions();
            fl.random.sole = rs.size() == 1;
            for (Region r : rs) live.add((RegionData) r.game);
        }
        var keep = request.keep();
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

        var previouslyPublished = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<RegionData, Boolean>());
        previouslyPublished.addAll(lastLive);
        for (RegionData d : live)
            if (!previouslyPublished.contains(d))
                d.random.setSeed(RandomState.regionSeed(d.fl.random.levelSeed(), server.getTickCount(), d.region.id));
        lastLive = live;
        scheduler.publish(live);

        // As in this tree's existing LandWait: let other regions' packet updates actually leave Netty
        // if the wait began inside the stock suspended-flush phase. Restore only connections we changed.
        var flushReleased = new java.util.ArrayList<net.minecraft.server.network.ServerGamePacketListenerImpl>();
        long t0 = 0;
        boolean wasWaiting = gate.serverWaits;
        try {
            for (net.minecraft.server.level.ServerPlayer p : server.getPlayerList().getPlayers()) {
                var connection = p.connection;
                if (connection == null || !((rustcore.mixin.free.FlushAccess) connection).rustcore$flushHeld()) continue;
                flushReleased.add(connection);
                connection.resumeFlushing();
            }
            t0 = System.nanoTime();
            long regionTicks0 = gate.endedTicks();
            chunkWaitParkFault = true;
            windowOpen = false;
            try {
                gate.releaseForChunkWait(keep);
                chunkWaitsReleased++;
                ChunkWait.count(Why.gateReleased);
            } catch (RuntimeException | Error e) {
                ChunkWait.count(Why.gateReleaseFault);
                throw e;
            }
            gate.serverWaits = true;
            try {
                scheduler.windowEnded(t0);
                scheduler.wake();
                while (!ready.getAsBoolean()) {
                    int polled = steps.poll(gate, null);
                    stepsPolled += polled;
                    boolean any = polled > 0;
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
                long p0 = System.nanoTime();
                long waited = p0 - t0;
                chunkWaitNanos += waited;
                chunkWaitMax = Math.max(chunkWaitMax, waited);
                try {
                    // Re-park everyone before releasing the keep set; in-flight ENTER/STOP can now finish.
                    gate.reparkAfterChunkWait();
                    boolean noted = false;
                    while (!gate.tryTakeAll()) {
                        if (!noted) {
                            noted = true;
                            ChunkWait.count(Why.reparkWaiting);
                        }
                        if (serveInPark(true)) break;
                        if (System.nanoTime() - p0 > STOP_LIMIT_NS) {
                            ChunkWait.count(Why.reparkTimeout);
                            logRegionThreads();
                            throw new IllegalStateException("[free] regions did not repark in 60 s after a movement chunk wait: " + gate.waits());
                        }
                        LockSupport.parkNanos(this, WAIT_PARK_NS);
                    }
                    windowOpen = true;
                    chunkWaitParkFault = false;
                    ChunkWait.count(Why.reparked);
                    ((ServerTimes) server).rustcore$keepAlive(KEEP_BEHIND_MS);
                } catch (RuntimeException | Error e) {
                    if (chunkWaitParkFault) ChunkWait.count(Why.reparkFault);
                    throw e;
                } finally {
                    gate.serverWaits = wasWaiting;
                    chunkWaitTicks += gate.endedTicks() - regionTicks0;
                    chunkWaitReparkNanos += System.nanoTime() - p0;
                }
            }
        } finally {
            for (var connection : flushReleased) connection.suspendFlushing();
        }
        throwIfFailed();
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null) fl.windowBegin();
        }
        return true;
    }

    final TickRound round = new TickRound();
    private boolean inBatch;

    private void collect(FreeLevel fl, List<RegionData> live) {
        List<Region> rs = fl.land.regions();
        fl.random.takeOver();
        fl.random.sole = rs.size() == 1;
        long seed = fl.random.levelSeed();
        int tick = server.getTickCount();
        for (Region r : rs) {
            RegionData d = (RegionData) r.game;
            d.random.setSeed(RandomState.regionSeed(seed, tick, r.id));
            live.add(d);
        }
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
        windowOpen = false;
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
                    throw new IllegalStateException("[free] Level tick timed out for " + fl.level.dimension().identifier());
                }
                LockSupport.parkNanos(this, 50_000L);
            });
            windowOpen = true;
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

    /** Polls chunk steps while the Server thread waits for regions or a saved-data lane. */
    void serveSteps() {
        stepsPolled += steps.poll(gate, null);
    }

    private void serve() {
        stepsPolled += steps.poll(gate, null);
        for (ServerLevel level : server.getAllLevels()) {
            for (int i = 0; i < 64 && level.getChunkSource().pollTask(); i++) serveRuns++;
        }
    }

    /** When true (default), serve chunk tasks one at a time during window park so parked regions do not wait for a whole batch. */
    private static final boolean PARK_SERVE_ONE = !"batch".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.parkServe"), "one"));

    /** Serves chunk steps and one chunk task at a time during window park, taking all regions as soon as they park. */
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

    /** Shutdown timeout after region threads fail to exit before halting the process (0 = never). */
    static final long STOP_HALT_MS = Long.getLong(rustcore.RubyProperties.key("ruby.free.stopHaltMs"), 90_000L);

    /** Halts a dedicated server if shutdown hangs after region threads fail to stop, since vanilla's watchdog will not fire during chunk-save waits. */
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

    /**
     * Routes server-bound tasks to the window queue while the free-mode loop is active (lockstep keeps vanilla's queue).
     * Tasks that slipped into vanilla's queue before looping became visible are drained first on window open to preserve per-thread order.
     */
    public static boolean tellWindow(Object loop, Runnable task) {
        Global g = current;
        if (g == null || !g.looping || loop != g.server || Lockstep.on()) return false;
        g.queue.add(task);
        return true;
    }

    /**
     * Intercepts BlockableEventLoop.pollTask: returns -1 to fall through to vanilla, 0 if blocked, or 1 if a window task ran.
     * Outside the window (or during a lockstep batch) regions are running, so no server task may run; inside the window, tasks poll from the window queue.
     */
    public static int pollWindow(Object loop) {
        Global g = current;
        if (g == null || !g.looping || loop != g.server) return -1;
        if (Lockstep.on()) return g.inBatch || Thread.currentThread() != g.thread ? 0 : -1;
        if (!g.windowOpen || Thread.currentThread() != g.thread) return 0;
        return g.queue.runNext(g.server) ? 1 : 0;
    }

    /** True if running this task inline on a region thread would re-queue itself indefinitely. */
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
            if (ChunkWait.active()) LOG.info(String.format(java.util.Locale.ROOT,
                "[free] movement chunk wait: released=%d total_ms=%.2f max_ms=%.2f other_region_ticks=%d repark_ms=%.2f prep_ms=%.2f prep_max_ms=%.2f | not released:%s",
                chunkWaitsReleased, chunkWaitNanos / 1e6, chunkWaitMax / 1e6, chunkWaitTicks, chunkWaitReparkNanos / 1e6,
                chunkWaitPrepNanos / 1e6, chunkWaitPrepMax / 1e6, ChunkWait.misses()));
            chunkWaitsReleased = chunkWaitNanos = chunkWaitMax = chunkWaitTicks = chunkWaitReparkNanos =
                chunkWaitPrepNanos = chunkWaitPrepMax = 0;
            if (LandWait.waits > 0) LOG.info("[free] teleports that waited for land while the regions went on: {}, longest {} ms", LandWait.waits, LandWait.longest / 1_000_000L);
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

    /** True if a non-region thread may write r's tick maps directly (outside region execution, in the window, or while holding r on the Server thread). */
    public static boolean mayWrite(Region r) {
        Global g = current;
        if (g == null || !THREADS) return true;
        if (Thread.currentThread() == g.thread) return !g.regionsRun || g.windowOpen || g.gate.serverHoldsUnlocked(r, g.turn);
        return !g.regionsRun;
    }

    public static boolean stepOnServer() {
        Global g = current;
        return g != null && THREADS && Thread.currentThread() == g.thread && g.regionsRun && !g.windowOpen && !Lockstep.on();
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
        if (g == null || !THREADS || target == null || Thread.currentThread() != g.thread || !g.regionsRun || g.windowOpen) return;
        if (g.gate.serverHoldsUnlocked(target, g.turn)) return;
        g.foreignWrites++;
        logSite(FOREIGN_SITES, site, target, true);
    }

    public static void checkServerWrite(Object level, int blockX, int blockZ, String site) {
        Global g = current;
        if (g == null || !THREADS || Thread.currentThread() != g.thread || !g.regionsRun || g.windowOpen) return;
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

    /**
     * protoChunkToFullChunk's body with ModernFix (COL1): wrap, and what the body's step hands to the ChunkMap's main thread executor
     * becomes a step of the same section too (StepCarryMixin). ModernFix's bugfix.chunk_deadlock redirects that thenApplyAsync to its
     * createSurrogateFuture: it waits with f.thenComposeAsync(identity, executor), which gets this step, and then runs the body with
     * thenApplyAsync on the main thread executor, submitted from inside the step when the wait completes; so the body runs as the step it is
     * without ModernFix, and ModernFix's own future and deadlock fix stay. Without ModernFix this is wrap.
     */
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

    /** Runs or queues a synchronous chunk operation as a section step; returns false if the caller may run the original body now. */
    public static boolean asStep(ServerLevel level, int cx, int cz, Runnable again) {
        FreeLevel fl = windowLevel(level);
        if (fl == null) return false;
        Global g = current;
        long s = FreeLevel.sectionOfChunk(cx, cz);
        if (g.serverUses(fl.land.owner(s))) return false;
        g.runAsStep(fl, s, ChunkPos.asLong(cx, cz), again);
        return true;
    }

    /** Wraps ChunkMap.save as a section step; returns null if the Server thread already holds the owner and may save now. */
    public static Boolean saveStep(ServerLevel level, ChunkAccess chunk, BooleanSupplier again, boolean scan) {
        // A clean check here would race tryMarkSaved after a new dirty edge on another thread.
        // The eager scanner already excludes clean chunks before calling save.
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
        // Match vanilla: return true for queued unsaved LEVELCHUNKs during scan so cooldown applies, false otherwise.
        return scan && chunk.getPersistedStatus().getChunkType() == net.minecraft.world.level.chunk.status.ChunkType.LEVELCHUNK;
    }

    public static boolean pollSteps() {
        Global g = current;
        if (!WINDOW || g == null || Thread.currentThread() != g.thread) return false;
        int n = g.steps.poll(g.gate, g.turn);
        g.stepsPolled += n;
        return n > 0;
    }
}
