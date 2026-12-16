package rustcore.free;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * Who may touch which region (plan section 3). One object, one short lock; waiting threads are woken with unpark.
 *
 * <p>A thread uses a region when it holds it (own region inside a unit, an entered region, a region the Server thread took) or when
 * it holds the STOP. At any moment at most one running thread uses a region or a lane. A waiting thread uses what it holds but does
 * not touch it; others may pass it only in two cases: the Server thread's chunk steps pass a thread that waits for a chunk (it lends
 * all it holds), and the oldest request of a proven circle of waits passes the next waiter in the circle (counted as {@link #nested}).
 * A waiting thread goes on only when no running thread uses anything it holds.
 *
 * <p>Waits for a region, the STOP, a lane or a chunk are edges of one graph. Only a real circle is broken.
 */
public final class Gate {
    public enum Kind { OWN, ENTER, STOP, LANE, CHUNK, STEP, TAKE }

    /** Fallback wake-up: every wait checks again after this long, even without unpark. Counted when that found a grant. */
    private static final long PARK_NS = 2_000_000;

    public static class Res {
        public final String name;
        /** Threads holding it, in the order they got it; several only when somebody passed a waiting holder. */
        final List<Ctx> holders = new ArrayList<>(2);

        Res(String name) {
            this.name = name;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    public static final class Stop extends Res {
        Stop() {
            super("STOP");
        }
    }

    /** A mod lane: a lock for shared mod state, taken before the unit where possible. */
    public static final class Lane extends Res {
        /**
         * Item 23: a short lane (saved data) is held only until the end of the entity, block entity or scheduled tick that took it
         * ({@link Gate#releaseShort}), not until the unit ends.
         */
        public final boolean shortHold;
        /** Item 23: region threads queued for this lane; while one is, a holder that let it go queues behind it instead of taking it again at once. */
        volatile int waiters;

        public Lane(String name) {
            this(name, false);
        }

        public Lane(String name, boolean shortHold) {
            super("lane " + name);
            this.shortHold = shortHold;
        }
    }

    public static final class Request {
        final Kind kind;
        final Ctx ctx;
        Res[] wants;
        final long seq;
        /** Waiting holders this request may pass, given by a circle break. */
        final Set<Ctx> pass = new HashSet<>();
        /** CHUNK: the chunk is there. */
        boolean ready;
        /** CHUNK: the step that loads it. */
        Step step;
        /**
         * CHUNK through {@link Gate#lend}: true, with the section, level and chunk; its step is not known, so the queued steps of that
         * section up to the last one that may be for this level and chunk count (null / ANY_CHUNK: unknown, matches every step).
         */
        boolean lends;
        long section;
        Object level;
        long chunk = Step.ANY_CHUNK;

        Request(Kind kind, Ctx ctx, Res[] wants, long seq) {
            this.kind = kind;
            this.ctx = ctx;
            this.wants = wants;
            this.seq = seq;
        }

        /**
         * Item 9: what is asked first, then its number and who asked. The old form ("STOP#118765 of Server region thread 1 for [STOP]"),
         * right after "Server region thread 1 waits", read as if the thread waited for itself.
         */
        @Override
        public String toString() {
            return kind + " " + java.util.Arrays.toString(wants) + " (#" + seq + ", asked by " + ctx + ")";
        }
    }

    /**
     * Chunk work of the Server thread that must enter the owner region of its section. The owner is looked up each time it is tried,
     * because land may have changed. Refused steps stay queued; the owner then parks at its next safe point.
     */
    public static final class Step {
        /** Steps of one section run in the order they were asked for. */
        public final long section;
        final Supplier<Region> owner;
        final Lane lane;
        final Runnable body;
        /** The waiting thread this step serves, or null. */
        Request forWaiter;
        /** The Server thread's request when it tries this step; also holds the circle-break permission. */
        Request asServer;
        Region wanting;
        /** Set under the lock when the body starts: a nested poll (body waits in managedBlock) must not run it again. */
        boolean running;
        public boolean done;

        /** No chunk known (a step or lend without one counts for every chunk of its section). */
        public static final long ANY_CHUNK = Long.MIN_VALUE;
        /** The level and chunk this step is for, so a lend only waits on steps it can really wait on (R7L); null / ANY_CHUNK: unknown. */
        public final Object level;
        public final long chunk;

        public Step(long section, Supplier<Region> owner, Lane lane, Runnable body) {
            this(section, null, ANY_CHUNK, owner, lane, body);
        }

        public Step(long section, Object level, long chunk, Supplier<Region> owner, Lane lane, Runnable body) {
            this.level = level;
            this.chunk = chunk;
            this.section = section;
            this.owner = owner;
            this.lane = lane;
            this.body = body;
        }
    }

    public final Ctx server = new Ctx("Server", true);
    public final Stop stop = new Stop();
    private final Set<Region> regions = new LinkedHashSet<>();
    private final List<Ctx> waiting = new ArrayList<>();
    private long seq;
    private int stopWanted;
    private Request serverStop;
    /** Part 1e: the Server thread holds every region for its window; no region may begin a tick meanwhile. */
    private volatile boolean holdAll;
    private final Steps steps;

    // Counters, under the lock.
    public long nested, grants, waits, timeoutGrants, breaks;
    /** Item 12 (diagnosis): Server thread only: chunk steps run and the time in their bodies (while holding the step's region). */
    public long stepRuns, stepNanos;
    /** Item 14 (diagnosis): when a region asked to park for the window last ended its tick (System.nanoTime). */
    public volatile long lastParkAt;
    /** Item 12: how deep the Server thread is in step bodies (nested steps count), and the saved data lanes it took inside them. */
    private int serverStepDepth;
    private final List<Lane> serverLanes = new ArrayList<>();
    public long serverLaneTakes, serverLaneWaits, serverLaneWaitNanos, serverLanePassed;
    /** Item 23 (from the agy/item21-create diagnosis): region threads' wait time per lane, nanoseconds, by the lane's name. */
    public final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> laneWaitNs = new java.util.concurrent.ConcurrentHashMap<>();
    /** Item 23: short lanes given back before the unit's end, and the takes of a short lane that queued behind a waiter. */
    public long shortReleases, shortYields;
    /** Last circle broken, for the log. */
    public String lastCircle = "";

    public Gate(Steps steps) {
        this.steps = steps;
        steps.gateIs(this);
        server.thread = Thread.currentThread();
    }

    // Regions: only the Server thread adds and removes them.

    public synchronized void register(Region r) {
        regions.add(r);
    }

    /** Adds a new region that the Server thread holds at once, for a split. */
    public synchronized void registerTaken(Region r) {
        regions.add(r);
        r.parkWanted = true;
        take(server, new Res[] {r});
    }

    public synchronized void unregister(Region r) {
        regions.remove(r);
    }

    public synchronized int regionCount() {
        return regions.size();
    }

    // Who uses what.

    private boolean uses(Ctx z, Res r) {
        if (r instanceof Region) return r.holders.contains(z) || stop.holders.contains(z);
        return r.holders.contains(z);
    }

    private void usersOf(Res r, Set<Ctx> out) {
        out.addAll(r.holders);
        if (r instanceof Region) {
            out.addAll(stop.holders);
        } else if (r instanceof Stop) {
            for (Region g : regions) out.addAll(g.holders);
        }
    }

    private static boolean passable(Request q, Ctx z) {
        return z.waiting != null && (q.kind == Kind.STEP && z.lending || q.pass.contains(z));
    }

    /** Threads that keep this request from being granted now. */
    private Set<Ctx> conflicts(Request q) {
        return conflicts(q, null);
    }

    /** As above; mate counts as the caller itself (another context of the same thread, part 1d). */
    private Set<Ctx> conflicts(Request q, Ctx mate) {
        Set<Ctx> users = new LinkedHashSet<>();
        for (Res r : q.wants) usersOf(r, users);
        users.remove(q.ctx);
        if (mate != null) users.remove(mate);
        users.removeIf(z -> passable(q, z));
        return users;
    }

    /**
     * A waiting thread may go on only while no running thread uses anything it holds. The users of each held resource as
     * {@link #usersOf} names them, looked at in place (no set built: this runs for every lane a region thread takes).
     */
    private boolean resumeBlocked(Ctx c) {
        for (int i = 0, n = c.held.size(); i < n; i++) {
            Res r = c.held.get(i);
            if (runningOther(r.holders, c)) return true;
            if (r instanceof Region) {
                if (runningOther(stop.holders, c)) return true;
            } else if (r instanceof Stop) {
                for (Region g : regions) if (runningOther(g.holders, c)) return true;
            }
        }
        return false;
    }

    private static boolean runningOther(List<Ctx> holders, Ctx c) {
        for (int i = 0, n = holders.size(); i < n; i++) {
            Ctx z = holders.get(i);
            if (z != c && z.waiting == null) return true;
        }
        return false;
    }

    private boolean behindRunning() {
        for (Region r : regions) {
            if (!r.behind) continue;
            for (Ctx z : r.holders) if (z.waiting == null && z.own == r) return true;
        }
        return false;
    }

    /**
     * -Druby.free.parkFirst (default true). A queued Server thread step that wants a region keeps that
     * region from its next unit (serverWants), so the step gets in between two units. While the window waits for the region to end its
     * tick (parkWanted and still ticking), that only made the park longer: the region waited for the step, the step for the Server thread,
     * which was busy with chunk work, and every other region, already parked, waited for this one. In load tests the cause
     * "step wants region" was 4 to 8 s per 10 s summed over the region threads. Now a region that is asked to park ends its tick first;
     * the step stays queued and runs when the region is parked (the Server thread holds every region in the window) or after it. A region
     * that waits for a chunk is not affected: CHUNK waits lend the region to the step as before.
     */
    public static final boolean PARK_FIRST = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.parkFirst")));

    /** Under the lock: a queued step of the Server thread holds this region back from its next unit. */
    private static boolean stepBlocks(Region r) {
        return r.serverWants != 0 && !(PARK_FIRST && r.parkWanted && r.ticking);
    }

    /** Ordered STOP: first only regions behind schedule park; when none of them runs, all others park too. */
    private boolean mustPark(Region r) {
        return stopWanted > 0 && (r.behind || !behindRunning());
    }

    private boolean grantable(Ctx c, Request q) {
        switch (q.kind) {
            case CHUNK:
                return q.ready && !resumeBlocked(c);
            case OWN: {
                Region r = (Region) q.wants[0];
                return !stepBlocks(r) && r.enterWants == 0 && !mustPark(r) && conflicts(q).isEmpty();
            }
            default:
                return conflicts(q).isEmpty() && !resumeBlocked(c);
        }
    }

    /** Returns what was not held before. */
    private List<Res> take(Ctx c, Res[] wants) {
        List<Res> added = new ArrayList<>(wants.length);
        for (Res r : wants) {
            if (r.holders.contains(c)) continue;
            r.holders.add(c);
            c.held.add(r);
            added.add(r);
        }
        return added;
    }

    private void releaseAll(Ctx c) {
        for (Res r : c.held) r.holders.remove(c);
        c.held.clear();
        c.releaseGen++;
        c.shortLanes = false;
        c.stopPinned = false;
    }

    /** Under the lock: something a waiter may wait for changed. */
    void changed() {
        wakeAll();
    }

    /**
     * Set by the Server thread around its wait loops (Global: lockstep, window park, shutdown); every gate change then unparks it. Outside
     * them it is unparked only while one of its queued steps waits for a region (serverWants), so a step that a lend or a release lets
     * pass runs at once also inside vanilla's waits (managedBlock, waitUntilNextTick). Its other work wakes it on its own path: Steps.add
     * unparks it, chunk tasks go through BlockableEventLoop.tell, a failure unparks it (Global.fail, Isolate.failed). A missed wake costs
     * at most the park of the loop, which is bounded.
     */
    public volatile boolean serverWaits;

    private void wakeAll() {
        for (Ctx z : waiting) {
            z.woken = true;
            LockSupport.unpark(z.thread);
        }
        Thread s = server.thread;
        if (s != Thread.currentThread() && (serverWaits || stepWaits())) LockSupport.unpark(s);
    }

    /** Under the lock: a queued step of the Server thread waits for a region (Gate.tryStep counts it in serverWants). */
    private boolean stepWaits() {
        for (Region r : regions) if (r.serverWants > 0) return true;
        return false;
    }

    /** Waits until granted. Holds the lock only for checks. */
    private void await(Ctx c, Request q) {
        synchronized (this) {
            register(c, q);
        }
        awaitRegistered(c, q);
    }

    /** Under the lock: the thread waits from now on. */
    private void register(Ctx c, Request q) {
        c.waiting = q;
        c.lending = q.kind == Kind.CHUNK;
        waiting.add(c);
        waits++;
        // A new waiter may be passable now.
        wakeAll();
    }

    private void awaitRegistered(Ctx c, Request q) {
        boolean first = true;
        int k = q.kind.ordinal();
        long last = System.nanoTime();
        boolean byServer = false;
        int why = -1;
        while (true) {
            long now = System.nanoTime();
            long dt = now - last;
            c.waitNs[k] += dt;
            if (byServer) c.waitServerNs[k] += dt;
            if (why >= 0) c.ownWhyNs[why] += dt;
            if (dt > 0 && q.kind == Kind.LANE && q.wants.length > 0 && q.wants[0] instanceof Lane l)
                laneWaitNs.computeIfAbsent(l.name, x -> new java.util.concurrent.atomic.AtomicLong()).addAndGet(dt);
            last = now;
            synchronized (this) {
                byServer = !server.held.isEmpty() && !server.held.contains(stop);
                if (q.kind == Kind.OWN) {
                    Region r = (Region) q.wants[0];
                    why = mustPark(r) ? 0 : stepBlocks(r) ? 1 : r.enterWants != 0 ? 2 : !conflicts(q).isEmpty() ? 3 : 4;
                }
                // Granted although nobody signalled a change since the last check: a missing wake-up somewhere.
                boolean unsignalled = !first && !c.woken;
                first = false;
                c.woken = false;
                if (grantable(c, q)) {
                    take(c, q.wants);
                    c.waiting = null;
                    c.lending = false;
                    waiting.remove(c);
                    grants++;
                    if (unsignalled) timeoutGrants++;
                    wakeAll();
                    return;
                }
                breakCircle(c);
            }
            LockSupport.parkNanos(this, PARK_NS);
        }
    }

    // Circles.

    /**
     * The requests whose grant this waiter needs. A chunk waiter needs its step, and before it every older step of the same section,
     * since steps of a section never overtake each other.
     */
    private List<Request> edges(Ctx a) {
        Request q = a.waiting;
        if (q == null || q.kind == Kind.OWN) return List.of();
        if (q.kind != Kind.CHUNK) return List.of(q);
        if (q.ready) return List.of();
        List<Step> wait;
        if (q.step != null) {
            if (q.step.done) return List.of();
            wait = steps.upTo(q.step);
        } else if (q.lends) {
            // A lender does not know which step loads its chunk: any step queued for the chunk's section may be it or one before it.
            wait = steps.queued(q.section);
            // Steps are keyed by section only, for all levels; the lent chunk's step, if queued, waits for the older ones of the key,
            // so the edges end at the last step that may be for the lent level and chunk. None queued: the lend waits on no step.
            int last = -1;
            for (int i = 0; i < wait.size(); i++) if (mayLoad(wait.get(i), q)) last = i;
            wait = wait.subList(0, last + 1);
        } else {
            return List.of();
        }
        List<Request> out = new ArrayList<>();
        for (Step s : wait) {
            s.asServer.wants = stepWants(s);
            out.add(s.asServer);
        }
        return out;
    }

    /** May this step be (or come with) the load a lend waits for? Unknown level or chunk on either side counts as yes. */
    private static boolean mayLoad(Step s, Request q) {
        return (s.level == null || q.level == null || s.level == q.level)
            && (s.chunk == Step.ANY_CHUNK || q.chunk == Step.ANY_CHUNK || s.chunk == q.chunk);
    }

    private boolean find(Ctx at, Ctx start, List<Ctx> path, List<Request> via, Set<Ctx> seen) {
        for (Request r : edges(at)) {
            for (Ctx z : conflicts(r)) {
                if (z.waiting == null || z == at) continue;
                path.add(at);
                via.add(r);
                if (z == start) return true;
                if (seen.add(z) && find(z, start, path, via, seen)) return true;
                path.remove(path.size() - 1);
                via.remove(via.size() - 1);
            }
        }
        return false;
    }

    /** If this waiter is part of a circle of waits, the oldest request in it may pass the next waiter. */
    private void breakCircle(Ctx start) {
        List<Ctx> path = new ArrayList<>();
        List<Request> via = new ArrayList<>();
        if (!find(start, start, path, via, new HashSet<>(List.of(start)))) return;
        int oldest = 0;
        for (int i = 1; i < via.size(); i++) if (via.get(i).seq < via.get(oldest).seq) oldest = i;
        Request q = via.get(oldest);
        Ctx next = path.get((oldest + 1) % path.size());
        if (q.pass.add(next)) {
            nested++;
            lastCircle = path + " oldest " + q + " passes " + next;
            wakeAll();
        }
        breaks++;
    }

    // Region threads.

    /** Before a region's tick. False if the region must park at tick end; it then does not tick. */
    public synchronized boolean beginTick(Ctx c, Region r) {
        if (r.parkWanted || r.retired || holdAll || r.frozen()) {
            wakeAll();
            return false;
        }
        if (r.ticking) throw new IllegalStateException(r + " ticks twice");
        r.ticking = true;
        c.own = r;
        c.thread = Thread.currentThread();
        return true;
    }

    public synchronized void endTick(Ctx c) {
        if (!c.held.isEmpty() || c.inUnit) throw new IllegalStateException(c + " ends a tick holding " + c.held);
        if (c.own.parkWanted) lastParkAt = System.nanoTime();
        c.own.ticking = false;
        c.own = null;
        wakeAll();
    }

    /** Starts a unit of the own region, with the lanes it needs taken first. Holds nothing while it waits. */
    public void beginUnit(Ctx c, Lane... lanes) {
        Res[] wants = new Res[lanes.length + 1];
        wants[0] = c.own;
        System.arraycopy(lanes, 0, wants, 1, lanes.length);
        Request q;
        synchronized (this) {
            if (c.inUnit || !c.held.isEmpty()) throw new IllegalStateException(c + " starts a unit holding " + c.held);
            q = new Request(Kind.OWN, c, wants, ++seq);
            if (grantable(c, q)) {
                take(c, wants);
                c.inUnit = true;
                return;
            }
        }
        await(c, q);
        synchronized (this) {
            c.inUnit = true;
        }
    }

    /**
     * Part 1d: beginUnit that never waits, for a region tick that runs on the Server thread (it cannot wait for itself). False means:
     * something wants the region first (a step, an ENTER, the STOP); the caller serves the steps and tries again.
     */
    public synchronized boolean tryBeginUnit(Ctx c, Lane... lanes) {
        if (c.inUnit || !c.held.isEmpty()) throw new IllegalStateException(c + " starts a unit holding " + c.held);
        Res[] wants = new Res[lanes.length + 1];
        wants[0] = c.own;
        System.arraycopy(lanes, 0, wants, 1, lanes.length);
        Request q = new Request(Kind.OWN, c, wants, ++seq);
        if (!grantable(c, q)) return false;
        take(c, wants);
        c.inUnit = true;
        return true;
    }

    /** Ends the unit: everything entered, the STOP and the lanes are given back. */
    public synchronized void endUnit(Ctx c) {
        releaseAll(c);
        c.inUnit = false;
        wakeAll();
    }

    /** Holds the region until the unit ends. The caller must look up the owner again afterwards: land may have changed. */
    public void enter(Ctx c, Region r) {
        Request q;
        synchronized (this) {
            if (uses(c, r)) return;
            q = new Request(Kind.ENTER, c, new Res[] {r}, ++seq);
            if (grantable(c, q)) {
                take(c, q.wants);
                return;
            }
            r.enterWants++;
        }
        try {
            await(c, q);
        } finally {
            synchronized (this) {
                r.enterWants--;
                wakeAll();
            }
        }
    }

    /** Gives back one region entered by mistake (it was retired meanwhile). */
    public synchronized void leave(Ctx c, Region r) {
        if (c.own == r && c.inUnit) return;
        r.holders.remove(c);
        c.held.remove(r);
        wakeAll();
    }

    /** Whether c holds the STOP now (every other region stands still), read under the lock. */
    public synchronized boolean holdsStop(Ctx c) {
        return c.held.contains(stop);
    }

    /** All other regions stand still until the unit ends (also when the STOP is held already for one task only: it is then kept, R5S). */
    public void stopAll(Ctx c) {
        stop(c, true);
    }

    /**
     * R5S: the STOP for one server task run in place. True if it was taken for this task alone: give it back with {@link #endTaskStop}
     * when the task returns. False if the unit held it before (it stays).
     */
    public boolean stopForTask(Ctx c) {
        synchronized (this) {
            if (c.held.contains(stop)) return false;
            c.stopPinned = false;
        }
        stop(c, false);
        return true;
    }

    /**
     * R5S: after a task whose STOP {@link #stopForTask} took: gives back only the STOP (the own region, entered regions and lanes stay),
     * unless a stopAll inside the task wants it until the unit ends.
     */
    public synchronized void endTaskStop(Ctx c) {
        if (c.stopPinned || !stop.holders.remove(c)) return;
        c.held.remove(stop);
        wakeAll();
    }

    /**
     * the unit keeps the STOP it holds until the unit ends, also when it was taken for one server task only (stopForTask):
     * a saved data object read under it may be used after the task, and without the STOP or its lane another region could use it too.
     */
    public synchronized void pinStop(Ctx c) {
        if (c.held.contains(stop)) c.stopPinned = true;
    }

    private void stop(Ctx c, boolean pin) {
        Request q;
        synchronized (this) {
            if (pin) c.stopPinned = true;
            if (c.held.contains(stop)) return;
            q = new Request(Kind.STOP, c, new Res[] {stop}, ++seq);
            if (grantable(c, q)) {
                take(c, q.wants);
                return;
            }
            stopWanted++;
            wakeAll();
        }
        try {
            await(c, q);
        } finally {
            synchronized (this) {
                stopWanted--;
                wakeAll();
            }
        }
    }

    /**
     * Item 12: the Server thread is about to use what a saved data lane guards. Inside a step body it takes the lane until the step ends,
     * after every region thread that holds it has ended its unit or waits in the gate (a waiting holder is paused at a gate call, as a
     * lender is for steps; passing it also keeps a region that waits for this step's region from closing a circle). Meanwhile it serves
     * other steps (serve), as the window park does. Outside a step body (and outside the window, where no region runs) it takes nothing
     * and returns false. Returns true when it holds the lane.
     */
    public boolean serverLane(Lane lane, Runnable serve) {
        long t0 = 0;
        boolean passed = false;
        while (true) {
            synchronized (this) {
                if (serverStepDepth == 0) return false;
                if (lane.holders.contains(server)) return true;
                boolean busy = false;
                for (Ctx z : lane.holders) {
                    if (z.waiting == null) busy = true;
                    else passed = true;
                }
                if (!busy) {
                    take(server, new Res[] {lane});
                    serverLanes.add(lane);
                    serverLaneTakes++;
                    if (passed) serverLanePassed++;
                    if (t0 != 0) serverLaneWaitNanos += System.nanoTime() - t0;
                    return true;
                }
                if (t0 == 0) {
                    t0 = System.nanoTime();
                    serverLaneWaits++;
                }
                passed = false;
            }
            boolean was = serverWaits;
            serverWaits = true; // a release (endUnit, a waiter) wakes this loop
            serverWantsLane = lane;
            try {
                serve.run();
                java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
            } finally {
                serverWaits = was;
                serverWantsLane = null;
            }
        }
    }

    /** whether any thread holds this lane, read under the gate's lock (the holders list is changed under it). */
    public synchronized boolean laneHeld(Lane lane) {
        return !lane.holders.isEmpty();
    }

    /** The STOP resource (item 12: a unit that holds it needs no lane). */
    public Res stopRes() {
        return stop;
    }

    /** A lane taken inside a unit. */
    public void lane(Ctx c, Lane lane) {
        lane(c, lane, false);
    }

    /**
     * As {@link #lane(Ctx, Lane)}; scoped: taken for one merged mod method and given back when it returns (ModLanes.scope,
     * {@link #releaseScoped}). Such a lane is not queued for round by round when free (the item 23 rule for short lanes): it is held for
     * microseconds and given back at once, so queueing behind a waiter made every call of every region wait for a park and a wake-up in turn
     * (on an Ad Astra test the threads holding Ad Astra's planet data lane waited so in getEntities, and the planet data waits went
     * from 4 s to 11 s per 37 s). Nor does it start the slice of the short lanes.
     */
    public void lane(Ctx c, Lane lane, boolean scoped) {
        Request q;
        synchronized (this) {
            if (lane.holders.contains(c)) return;
            // The common case, a free lane taken by a running thread: what grantable decides for it (nobody else holds the lane, so no
            // conflict; resumeBlocked), without the request and the sets it builds. Merged mod methods take scoped lanes tens of
            // thousands of times a second.
            if (lane.holders.isEmpty() && (scoped || !lane.shortHold || lane.waiters == 0) && !resumeBlocked(c)) {
                ++seq;
                lane.holders.add(c);
                c.held.add(lane);
                if (lane.shortHold && !scoped) shortTaken(c);
                return;
            }
            q = new Request(Kind.LANE, c, new Res[] {lane}, ++seq);
            // Item 23: a short lane given back at the end of an entity is asked for again at the next one; with another region queued
            // for it, this one queues too, so the lane goes round instead of staying with the thread that reads it most.
            if ((scoped || !lane.shortHold || lane.waiters == 0) && grantable(c, q)) {
                take(c, q.wants);
                if (lane.shortHold && !scoped) shortTaken(c);
                return;
            }
            if (lane.shortHold && !scoped && lane.waiters > 0) shortYields++;
            lane.waiters++;
        }
        try {
            await(c, q);
        } finally {
            synchronized (this) {
                lane.waiters--;
                if (lane.shortHold && !scoped && lane.holders.contains(c)) shortTaken(c);
            }
        }
    }

    /** Under the lock: c got a short lane; the first one starts its slice. */
    private static void shortTaken(Ctx c) {
        if (!c.shortLanes) {
            c.shortLanes = true;
            c.shortSince = System.nanoTime();
        }
    }

    /**
     * Item 23: should the thread give its short lanes back at the end of this entity? Only when another thread is queued for one of them
     * and it has held them for slice nanoseconds: handing a lane over after every entity made two busy regions wait for each other at every
     * entity (a 200-zombie region dropped to 15.8 TPS in a test); with nobody queued the lanes stay to the unit's end, as before.
     * Read without the lock (a hint; the release itself takes it).
     */
    public static boolean shortDue(Ctx c, long slice) {
        if (!c.shortLanes || System.nanoTime() - c.shortSince < slice) return false;
        for (int i = 0, n = c.held.size(); i < n; i++) {
            Res r;
            try {
                r = c.held.get(i);
            } catch (IndexOutOfBoundsException e) {
                return true;
            }
            if (r instanceof Lane l && l.shortHold && l.waiters > 0) return true;
        }
        return false;
    }

    /**
     * Item 23: the end of one entity, block entity or scheduled tick of a unit: the short lanes this thread holds are given back (saved
     * data read in that entity's tick), so other regions that read the same saved data go on between this region's entities instead of
     * after its whole unit. Only the thread itself calls this, while it runs; the region, the STOP and the other lanes stay held.
     */
    public void releaseShort(Ctx c) {
        synchronized (this) {
            boolean any = false;
            for (java.util.Iterator<Res> it = c.held.iterator(); it.hasNext(); ) {
                Res r = it.next();
                if (r instanceof Lane l && l.shortHold) {
                    r.holders.remove(c);
                    it.remove();
                    any = true;
                }
            }
            c.shortLanes = false;
            if (any) {
                c.releaseGen++;
                shortReleases++;
                changed();
            }
        }
    }

    /** Under the lock: may z, queued in the gate, go on once lanes[from, to) are given back (releaseScoped)? */
    private static boolean wokenBy(Ctx z, Lane[] lanes, int from, int to) {
        Request q = z.waiting;
        if (q == null || q.kind != Kind.LANE) return true;
        for (int i = from; i < to; i++) {
            Lane l = lanes[i];
            for (Res r : q.wants) if (r == l) return true;
            if (z.held.contains(l)) return true;
        }
        return false;
    }

    /**
     * defaults-perf (work 9, item 18): the lanes a merged mod method took for itself go back when it returns, not at the end of the
     * entity or the unit (ModLanes.scope). Only the thread itself calls this, with lanes it took in that method; gen is
     * {@link Ctx#releaseGen} when it took them: if lanes left this context since (a short release or the unit's end), they may have been
     * taken again for something else, so they stay until the next of those.
     */
    public void releaseScoped(Ctx c, Lane[] lanes, int from, int to, int gen) {
        synchronized (this) {
            if (c.releaseGen != gen) return;
            boolean any = false, shortLeft = false;
            for (int i = from; i < to; i++) {
                Lane l = lanes[i];
                if (l.holders.remove(c)) {
                    c.held.remove(l);
                    any = true;
                }
            }
            if (!any) return;
            for (Res r : c.held) if (r instanceof Lane l && l.shortHold) shortLeft = true;
            if (!shortLeft) c.shortLanes = false;
            scopedReleases++;
            // A scoped release comes tens of thousands of times a second (every merged mod method of every entity): only the threads
            // queued in the gate and a Server thread that waits for one of these lanes (serverLane) can go on because of it, so the
            // Server thread is not woken at every call while it parks in its lockstep or window waits (wakeAll would, serverWaits).
            // Only a thread whose request is not a lane request, wants one of these lanes, or holds one of them as well can go on because of
            // this release; waking every queued thread at every call (hundreds of thousands a minute) made the threads queued for a saved
            // data lane spin through the gate on a 4-core machine.
            for (Ctx z : waiting) {
                if (!wokenBy(z, lanes, from, to)) continue;
                z.woken = true;
                LockSupport.unpark(z.thread);
            }
            Lane sw = serverWantsLane;
            if (sw != null) for (int i = from; i < to; i++) if (lanes[i] == sw) {
                LockSupport.unpark(server.thread);
                break;
            }
        }
    }

    /** defaults-perf: the lane the Server thread waits for in {@link #serverLane}, or null. */
    private volatile Lane serverWantsLane;

    /** defaults-perf: lanes given back when the merged mod method that took them returned. */
    public long scopedReleases;

    /** A worker needs the server's chunk executor. Read under the same lock as register and grant. */
    public synchronized boolean hasChunkWaiter() {
        for (Ctx c : waiting) if (c.lending) return true;
        return false;
    }

    /** Waits for a chunk the Server thread loads with the given step. Everything held is lent to the Server thread's chunk steps. */
    public void awaitChunk(Ctx c, Step step) {
        Request q;
        synchronized (this) {
            q = new Request(Kind.CHUNK, c, new Res[0], ++seq);
            q.step = step;
            step.forWaiter = q;
            step.asServer = new Request(Kind.STEP, server, stepWants(step), q.seq);
        }
        // Queued before the wait starts, so the circle search sees it.
        steps.add(step);
        await(c, q);
    }

    /**
     * Part 1e: a region thread inside a unit waits for something only the Server thread can give (a chunk it loads through the original
     * off-thread route). Meanwhile it lends all it holds to the Server thread's chunk steps, as for {@link #awaitChunk}; afterwards it goes on
     * only when no step uses what it holds. Without a level and chunk, every step queued for the chunk's section is an edge of this wait in the circle search.
     */
    public <T> T lend(Ctx c, long section, java.util.function.Supplier<T> call) {
        return lend(c, section, null, Step.ANY_CHUNK, call);
    }

    /** As above, for a chunk of a known level: only queued steps that may be for that level and chunk (and the older ones of the section) are edges. */
    public <T> T lend(Ctx c, long section, Object level, long chunk, java.util.function.Supplier<T> call) {
        Request q;
        synchronized (this) {
            q = new Request(Kind.CHUNK, c, new Res[0], ++seq);
            q.lends = true;
            q.section = section;
            q.level = level;
            q.chunk = chunk;
            register(c, q);
        }
        try {
            return call.get();
        } finally {
            synchronized (this) {
                q.ready = true;
            }
            awaitRegistered(c, q);
        }
    }

    // The window of part 1e: all regions parked at the end of their tick, held by the Server thread.

    /**
     * Ordered parking for the window: first only the regions behind schedule are asked to park at the end of their tick; when none of them
     * runs any more (or all is true), all regions are asked. Returns true when all regions were asked.
     */
    public synchronized boolean windowPark(boolean all) {
        boolean behindTicking = false;
        if (!all) {
            for (Region r : regions) {
                if (!r.behind) continue;
                if (!r.parkWanted) {
                    r.parkWanted = true;
                    wakeAll();
                }
                if (r.ticking) behindTicking = true;
            }
            if (behindTicking) return false;
        }
        for (Region r : regions) r.parkWanted = true;
        wakeAll();
        return true;
    }

    /** True when every region is parked at the end of its tick; the Server thread then holds them all until {@link #releaseWindow}. */
    public synchronized boolean tryTakeAll() {
        for (Region r : regions) if (r.ticking || !r.parkWanted) return false;
        Request q = new Request(Kind.TAKE, server, regions.toArray(new Res[0]), 0);
        if (!conflicts(q).isEmpty()) return false;
        take(server, q.wants);
        holdAll = true;
        return true;
    }

    /** Ends the window: everything the Server thread holds is given back and all regions may tick again. */
    public synchronized void releaseWindow() {
        releaseAll(server);
        holdAll = false;
        for (Region r : regions) r.parkWanted = false;
        wakeAll();
    }

    /** Read without the lock, as a hint for the scheduler. */
    public boolean holdsAll() {
        return holdAll;
    }

    /** Regions now registered (VOID included), a copy. */
    public synchronized List<Region> regionsNow() {
        return new ArrayList<>(regions);
    }

    // The Server thread.

    /** Under the lock, when a step is queued. */
    void prepare(Step s) {
        if (s.asServer == null) s.asServer = new Request(Kind.STEP, server, stepWants(s), ++seq);
    }

    private Res[] stepWants(Step s) {
        Region r = s.owner.get();
        return s.lane == null ? new Res[] {r} : new Res[] {r, s.lane};
    }

    /** Runs the step if its region (and lane) can be entered now; otherwise it stays queued and the region parks at its next safe point. */
    public boolean tryStep(Step s) {
        return tryStep(s, null);
    }

    /** As above; mate is another context of the Server thread (part 1d: the region tick it runs), which a step may pass. */
    public boolean tryStep(Step s, Ctx mate) {
        List<Res> taken;
        synchronized (this) {
            if (s.running) return false;
            prepare(s);
            s.asServer.wants = stepWants(s);
            Region r = (Region) s.asServer.wants[0];
            if (s.wanting != null && s.wanting != r) {
                s.wanting.serverWants--;
                s.wanting = null;
                wakeAll();
            }
            if (!conflicts(s.asServer, mate).isEmpty()) {
                if (s.wanting == null) {
                    s.wanting = r;
                    r.serverWants++;
                }
                return false;
            }
            if (s.wanting != null) {
                s.wanting.serverWants--;
                s.wanting = null;
            }
            taken = take(server, s.asServer.wants);
            s.running = true;
        }
        long t0 = System.nanoTime();
        int laneMark;
        synchronized (this) {
            serverStepDepth++;
            laneMark = serverLanes.size();
        }
        try {
            s.body.run();
        } finally {
            stepNanos += System.nanoTime() - t0;
            stepRuns++;
            synchronized (this) {
                serverStepDepth--;
                // Item 12: the lanes this step took (serverLane) end with it.
                while (serverLanes.size() > laneMark) {
                    Lane l = serverLanes.remove(serverLanes.size() - 1);
                    l.holders.remove(server);
                    server.held.remove(l);
                }
                // Only what the step took: the Server thread may hold regions for a land change meanwhile.
                for (Res r : taken) {
                    r.holders.remove(server);
                    server.held.remove(r);
                }
                s.done = true;
                steps.finished(s);
                if (s.forWaiter != null) s.forWaiter.ready = true;
                wakeAll();
            }
        }
        return true;
    }

    /** The window: asks all regions to park at their next safe point. */
    public synchronized void wantStop() {
        if (serverStop != null) return;
        serverStop = new Request(Kind.STOP, server, new Res[] {stop}, ++seq);
        stopWanted++;
        wakeAll();
    }

    /** True when the Server thread holds the STOP. Never waits, so the caller can keep serving chunk steps. */
    public synchronized boolean tryStop() {
        if (serverStop == null) throw new IllegalStateException("wantStop first");
        if (!conflicts(serverStop).isEmpty()) return false;
        take(server, serverStop.wants);
        serverStop = null;
        stopWanted--;
        return true;
    }

    /** For merge, split and FOLD: the regions park at the end of their tick. */
    public synchronized void wantPark(Collection<Region> rs) {
        for (Region r : rs) r.parkWanted = true;
        wakeAll();
    }

    /** True when all these regions are parked at tick end and the Server thread holds them. */
    public synchronized boolean tryTake(Collection<Region> rs) {
        Request q = new Request(Kind.TAKE, server, rs.toArray(new Res[0]), 0);
        for (Region r : rs) if (r.ticking || !r.parkWanted) return false;
        if (!conflicts(q).isEmpty()) return false;
        take(server, q.wants);
        return true;
    }

    public synchronized void unpark(Collection<Region> rs) {
        for (Region r : rs) r.parkWanted = false;
        wakeAll();
    }

    /** What the Server thread holds now (a copy). */
    public synchronized Set<Res> serverHeld() {
        return new HashSet<>(server.held);
    }

    /** Gives back all the Server thread holds except what it held before (a land change inside a step or inside the window). */
    public synchronized void releaseServerExcept(Set<Res> keep) {
        for (java.util.Iterator<Res> it = server.held.iterator(); it.hasNext();) {
            Res r = it.next();
            if (keep != null && keep.contains(r)) continue;
            r.holders.remove(server);
            it.remove();
        }
        wakeAll();
    }

    /** Gives back all the Server thread holds. */
    public synchronized void releaseServer() {
        releaseAll(server);
        wakeAll();
    }

    // Checks.

    /** May this thread touch this region or lane right now? */
    public synchronized boolean mayTouch(Ctx c, Res r) {
        return c.waiting == null && uses(c, r);
    }

    /**
     * Server thread only, without the lock: does the Server thread (or mate, its inline region turn) hold r or the STOP? Only the Server
     * thread changes what these two contexts hold (steps, the window, splits, the inline turn's units), and the Server thread never waits
     * in the gate, so its own reads of their held lists are exact. Used by the tick mailbox (RegionTicks) and the foreign write counter.
     */
    public boolean serverHoldsUnlocked(Res r, Ctx mate) {
        List<Res> h = server.held;
        for (int i = 0, n = h.size(); i < n; i++) {
            Res x = h.get(i);
            if (x == r || x == stop) return true;
        }
        if (mate != null) {
            List<Res> m = mate.held;
            for (int i = 0, n = m.size(); i < n; i++) if (m.get(i) == r) return true;
        }
        return false;
    }

    /** asked to park and still ticking (what a park wait waits for). */
    public synchronized boolean parkPending(Region r) {
        return r.parkWanted && r.ticking;
    }

    public synchronized boolean isParked(Region r) {
        return r.parkWanted && !r.ticking;
    }

    /**
     * WATCHDOG: one thread's state in the gate, for a stall report: its own region, whether it is inside a unit, what it holds, and, if it
     * waits, for what and who keeps that from being granted (the threads that use what it wants, or for a chunk the steps it needs).
     */
    public synchronized String describe(Ctx c) {
        StringBuilder out = new StringBuilder();
        out.append(c).append(": own ").append(c.own).append(c.inUnit ? ", in a unit" : ", outside a unit").append(", holds ").append(c.held);
        Request q = c.waiting;
        if (q == null) {
            out.append(", not waiting in the gate");
            return out.toString();
        }
        out.append(", waits ").append(q).append(c.lending ? " (lending)" : "");
        if (q.kind == Kind.CHUNK) {
            out.append(q.ready ? ", chunk ready, resume blocked by running users of what it holds" : ", for the Server thread to load the chunk");
        }
        Set<Ctx> by = new LinkedHashSet<>();
        if (q.kind != Kind.CHUNK) by.addAll(conflicts(q));
        else if (q.ready) {
            Set<Ctx> users = new LinkedHashSet<>();
            for (Res r : c.held) usersOf(r, users);
            for (Ctx z : users) if (z != c && z.waiting == null) by.add(z);
        }
        if (q.kind == Kind.OWN) {
            Region r = (Region) q.wants[0];
            if (r.serverWants > 0) out.append(", a Server thread step wants the region");
            if (r.enterWants > 0) out.append(", ").append(r.enterWants).append(" ENTER wanted");
            if (mustPark(r)) out.append(", a STOP is wanted");
        }
        for (Request e : edges(c)) if (e != q) for (Ctx z : conflicts(e)) by.add(z);
        out.append(", blocked by ").append(by);
        for (Ctx z : by) out.append("; ").append(z).append(z.waiting == null ? " runs" : " waits " + z.waiting).append(" holding ").append(z.held);
        return out.toString();
    }

    /**
     * Who waits for what, for a hang report: per waiting thread what it asked for, what it holds meanwhile and who keeps the request from
     * being granted, each of those with whether it runs (inside or outside a unit) or waits itself, and what it holds. A request never
     * waits for its own thread (conflicts leaves the asker out), so the asker is never among the threads it is blocked by.
     */
    public synchronized String waits() {
        StringBuilder out = new StringBuilder();
        for (Ctx z : waiting) {
            Request q = z.waiting;
            out.append(z).append(" waits for ").append(q.kind).append(' ').append(java.util.Arrays.toString(q.wants)).append(" (#").append(q.seq)
                .append(z.lending ? ", lending" : "").append("), holding ").append(z.held);
            List<Request> es = edges(z);
            Set<Ctx> by = new LinkedHashSet<>();
            for (Request r : es) by.addAll(conflicts(r));
            if (q.kind == Kind.CHUNK) {
                out.append(q.ready ? ", chunk ready" : es.isEmpty() ? ", for the Server thread to load the chunk" : ", behind " + es.size() + " chunk step(s) of the Server thread");
            }
            if (q.kind == Kind.OWN) {
                Region r = (Region) q.wants[0];
                if (r.parkWanted) out.append(", its region is to park for the window");
                if (r.serverWants > 0) out.append(", a Server thread step wants its region");
                if (r.enterWants > 0) out.append(", ").append(r.enterWants).append(" ENTER wanted");
                if (stopWanted > 0) out.append(", a STOP is wanted");
            }
            if (q.kind == Kind.STOP) out.append(", until every other region thread is out of its unit");
            if (by.isEmpty()) out.append("; blocked by no thread now");
            else {
                out.append("; blocked by ");
                boolean first = true;
                for (Ctx b : by) {
                    if (!first) out.append(", ");
                    first = false;
                    out.append(b).append(" (");
                    if (b.waiting != null) out.append("waits for ").append(b.waiting.kind).append(" #").append(b.waiting.seq);
                    else out.append(b.server ? "runs" : b.inUnit ? "runs a unit" : "runs outside a unit");
                    out.append(", holds ").append(b.held).append(')');
                }
            }
            out.append("; ");
        }
        out.append("the Server thread holds ").append(server.held).append("; STOPs wanted: ").append(stopWanted);
        return out.toString();
    }
}
