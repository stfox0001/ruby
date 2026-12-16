package rustcore.free;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * A pool of region threads with an earliest-start-first scheduler, and the Server thread (the caller) with windows and chunk steps.
 * Counts every touch of a region or lane by a thread that may not touch it, and every time two threads were inside one at once.
 */
final class Sim {
    interface Body {
        void tick(Ctx c, Region r, Random random);
    }

    static final long HANG_NS = 10_000_000_000L;

    final Steps steps = new Steps();
    final Gate gate;
    final Clock clock = new Clock(1000, 0);
    final Land land;
    final long periodNs;
    final long seed;
    volatile boolean stopping;
    final AtomicLong ticks = new AtomicLong(), units = new AtomicLong(), violations = new AtomicLong(), overlaps = new AtomicLong();
    volatile String firstViolation, firstOverlap;
    long windows, maxWindowNs, windowNs;
    private final ConcurrentHashMap<Gate.Res, AtomicInteger> inUse = new ConcurrentHashMap<>();
    private final Random serverRandom;

    private final Object sched = new Object();
    private List<Region> regions = List.of();
    private final Map<Region, Long> next = new HashMap<>();
    private final Set<Region> running = new HashSet<>();
    private final List<Thread> pool = new ArrayList<>();
    private Body body;

    /** Watchdog: last tick in LoadClock and wall time; start of the current wait in both; slow = a wait was extended for a busy machine. */
    private long lastProgress = LoadClock.now(), lastProgressWall = System.nanoTime(), lastTicks = -1, waitLoad = lastProgress, waitWall = lastProgressWall;
    private boolean slow;

    Sim(long seed, long periodNs) {
        this.seed = seed;
        this.periodNs = periodNs;
        steps.serverIs(Thread.currentThread());
        gate = new Gate(steps);
        land = new Land(gate, clock, this::serve);
        serverRandom = new Random(seed * 1000 + 1);
    }

    void start(int threads, Body body) {
        this.body = body;
        for (int i = 0; i < threads; i++) {
            int n = i;
            Thread t = new Thread(() -> loop(n), "pool-" + i);
            t.setDaemon(true);
            pool.add(t);
            t.start();
        }
    }

    void setRegions(List<Region> rs) {
        synchronized (sched) {
            regions = rs;
            long now = System.nanoTime();
            for (Region r : rs) next.putIfAbsent(r, now);
        }
    }

    private Region pick() {
        synchronized (sched) {
            long now = System.nanoTime();
            Region best = null;
            long bestAt = Long.MAX_VALUE;
            for (Region r : regions) {
                if (running.contains(r)) continue;
                long at = next.getOrDefault(r, now);
                if (at <= now && at < bestAt) {
                    best = r;
                    bestAt = at;
                }
            }
            if (best != null) {
                running.add(best);
                best.behind(gate, now - bestAt > periodNs);
            }
            return best;
        }
    }

    private void done(Region r) {
        synchronized (sched) {
            running.remove(r);
            long ideal = next.getOrDefault(r, 0L) + periodNs;
            // Missed ticks are dropped.
            next.put(r, Math.max(System.nanoTime(), ideal));
        }
    }

    private void loop(int n) {
        Ctx c = new Ctx("pool-" + n, false);
        Random random = new Random(seed * 100 + n);
        while (!stopping) {
            Region r = pick();
            if (r == null) {
                LockSupport.parkNanos(50_000);
                continue;
            }
            try {
                if (gate.beginTick(c, r)) {
                    try {
                        body.tick(c, r, random);
                    } finally {
                        gate.endTick(c);
                    }
                    ticks.incrementAndGet();
                }
            } catch (Throwable e) {
                ModelTest.check(false, "region thread threw " + e);
                e.printStackTrace();
                stopping = true;
            } finally {
                done(r);
            }
        }
    }

    /** One thread inside a region or lane; counts what should never happen. */
    void touch(Ctx c, Gate.Res r, Random random) {
        if (!gate.mayTouch(c, r)) {
            violations.incrementAndGet();
            if (firstViolation == null) firstViolation = c + " touched " + r + " holding " + c.held;
        }
        busy(r, true);
        ModelTest.work(random);
        busy(r, false);
    }

    void busy(Gate.Res r, boolean start) {
        AtomicInteger u = inUse.computeIfAbsent(r, k -> new AtomicInteger());
        if (start) {
            if (u.incrementAndGet() != 1) {
                overlaps.incrementAndGet();
                if (firstOverlap == null) firstOverlap = Thread.currentThread().getName() + " in " + r;
            }
        } else {
            u.decrementAndGet();
        }
    }

    /** The Server thread's work while it waits: chunk steps. */
    void serve() {
        steps.poll(gate);
        watchdog();
        Thread.yield();
    }

    /** The window: all regions stopped, a few touched, the shared clock moves. */
    void window() {
        long start = System.nanoTime();
        gate.wantStop();
        while (!gate.tryStop()) serve();
        List<Region> rs;
        synchronized (sched) {
            rs = regions;
        }
        long furthest = 0;
        for (Region r : rs) furthest = Math.max(furthest, r.clock.shown());
        for (int i = 0; i < 3 && !rs.isEmpty(); i++) touch(gate.server, rs.get(serverRandom.nextInt(rs.size())), serverRandom);
        clock.window(furthest);
        gate.releaseServer();
        long ns = System.nanoTime() - start;
        windows++;
        windowNs += ns;
        maxWindowNs = Math.max(maxWindowNs, ns);
    }

    /**
     * No region tick for HANG_NS of LoadClock time is a hang, as before, unless the machine was busy over that wait (LoadClock ran at least
     * BUSY_WAIT times slower than the wall clock): then the threads are printed once and the watchdog waits on, up to WALL_CAP_NS of wall time
     * without a tick. A deadlock leaves the CPU to others, so on a free machine it still fails after HANG_NS.
     */
    void watchdog() {
        long now = LoadClock.now(), wall = System.nanoTime();
        long t = ticks.get();
        if (t != lastTicks) {
            if (slow) System.out.println("  slow, not hung: region ticks again after " + (wall - lastProgressWall) / 1_000_000L + " ms wall");
            lastTicks = t;
            lastProgress = waitLoad = now;
            lastProgressWall = waitWall = wall;
            slow = false;
        } else if (wall - lastProgressWall > LoadClock.WALL_CAP_NS) {
            hang("no region tick for " + LoadClock.WALL_CAP_NS / 1_000_000_000L + " s of wall time");
        } else if (now - waitLoad > HANG_NS) {
            double ratio = (double) (wall - waitWall) / (now - waitLoad);
            String why = String.format("no region tick for %d s (load-adjusted; wall %d ms since the last tick, wall/load %.1fx over the last %d s)",
                HANG_NS / 1_000_000_000L, (wall - lastProgressWall) / 1_000_000L, ratio, HANG_NS / 1_000_000_000L);
            if (ratio < LoadClock.BUSY_WAIT) hang(why);
            if (!slow) dump("SLOW? " + why + "; the machine is busy, waiting on");
            else System.out.println("  still " + why + "; waiting on");
            slow = true;
            waitLoad = now;
            waitWall = wall;
        }
    }

    void hang(String why) {
        dump("HANG " + why);
        ModelTest.check(false, "deadlock or hang: " + why);
        System.out.println("FAILED: " + ModelTest.FAILED);
        System.exit(1);
    }

    private void dump(String why) {
        System.out.println(why);
        System.out.println("waits: " + gate.waits());
        for (ThreadInfo info : ManagementFactory.getThreadMXBean().dumpAllThreads(false, false)) {
            if (info.getThreadName().startsWith("pool-") || info.getThreadName().equals("main")) {
                System.out.println(info.getThreadName() + " " + info.getThreadState());
                StackTraceElement[] st = info.getStackTrace();
                for (int i = 0; i < Math.min(12, st.length); i++) System.out.println("    at " + st[i]);
            }
        }
    }

    /** Stops the pool. Keeps serving chunk steps until every region thread has left. */
    void stop() {
        stopping = true;
        long start = LoadClock.now(), wallStart = System.nanoTime();
        while (pool.stream().anyMatch(Thread::isAlive)) {
            steps.poll(gate);
            LockSupport.parkNanos(100_000);
            // HANG_NS of LoadClock time; on a busy machine longer, up to WALL_CAP_NS of wall time.
            if (LoadClock.now() - start > HANG_NS && LoadClock.ratio(wallStart, start) < LoadClock.BUSY_WAIT
                || System.nanoTime() - wallStart > LoadClock.WALL_CAP_NS) hang("region threads do not end");
        }
    }

    String counters() {
        synchronized (gate) {
            return String.format("ticks=%d units=%d windows=%d avgWindowUs=%.0f maxWindowMs=%.1f gateWaits=%d grants=%d nested=%d circleChecks=%d timeoutGrants=%d violations=%d overlaps=%d",
                ticks.get(), units.get(), windows, windows == 0 ? 0 : windowNs / 1e3 / windows, maxWindowNs / 1e6, gate.waits, gate.grants, gate.nested, gate.breaks,
                gate.timeoutGrants, violations.get(), overlaps.get());
        }
    }
}
