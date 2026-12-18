package rustcore.free;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/** Arbitrates region, STOP, lane and chunk ownership under one gate lock; at most one running thread uses each resource.
 * Idle holders may be passed only by chunk steps while lending or by the oldest request in a cycle; resume waits for idle resources. */
public final class Gate {
    public enum Kind { OWN, ENTER, STOP, LANE, CHUNK, STEP, TAKE }

    /** Fallback wake-up interval when an unpark is missed. */
    private static final long PARK_NS = 2_000_000;

    public static class Res {
        public final String name;
        /** Threads holding this resource; multiple only when passing a waiting holder. */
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

    /** Shared mod state lock, taken before a unit where possible. */
    public static final class Lane extends Res {
        /** Released at the end of the entity, block entity, or scheduled tick instead of the unit. */
        public final boolean shortHold;
        /** Queued region threads; while non-zero, a releasing holder queues behind them. */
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
        /** Waiting holders this request may pass due to cycle breaking. */
        final Set<Ctx> pass = new HashSet<>();
        boolean ready;
        Step step;
        /** Lend wait: matches queued steps of this section up to the last matching level/chunk. */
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

        @Override
        public String toString() {
            return kind + " " + java.util.Arrays.toString(wants) + " (#" + seq + ", asked by " + ctx + ")";
        }
    }

    /** Server-thread chunk work that enters its section's owner region (re-resolved on retry).
     * Refused steps stay queued while the owner parks at its next safe point. */
    public static final class Step {
        /** Steps of a section run in submission order. */
        public final long section;
        final Supplier<Region> owner;
        final Lane lane;
        final Runnable body;
        Request forWaiter;
        Request asServer;
        Region wanting;
        /** Set under the gate lock when the body starts so nested polls do not re-run it. */
        boolean running;
        public boolean done;

        /** Unknown chunk marker; matches every chunk of the section. */
        public static final long ANY_CHUNK = Long.MIN_VALUE;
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
    /** Server thread holds all regions for its window; no region may begin a tick. */
    private volatile boolean holdAll;
    private final Steps steps;

    public long nested, grants, waits, timeoutGrants, breaks;
    public long stepRuns, stepNanos;
    // Count successful tick bodies before the Server thread can take the region.
    private long endedTicks;
    public synchronized long endedTicks() { return endedTicks; }

    public volatile long lastParkAt;
    private int serverStepDepth;
    private final List<Lane> serverLanes = new ArrayList<>();
    public long serverLaneTakes, serverLaneWaits, serverLaneWaitNanos, serverLanePassed;
    public final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> laneWaitNs = new java.util.concurrent.ConcurrentHashMap<>();
    public long shortReleases, shortYields;
    public String lastCircle = "";

    public Gate(Steps steps) {
        this.steps = steps;
        steps.gateIs(this);
        server.thread = Thread.currentThread();
    }

    // Region registration: Server thread only.

    public synchronized void register(Region r) {
        regions.add(r);
    }

    /** Registers a new region already held by the Server thread (for a split). */
    public synchronized void registerTaken(Region r) {
        regions.add(r);
        r.parkWanted = true;
        want(r);
        take(server, new Res[] {r});
    }

    public synchronized void unregister(Region r) {
        regions.remove(r);
    }

    public synchronized int regionCount() {
        return regions.size();
    }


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

    private Set<Ctx> conflicts(Request q) {
        return conflicts(q, null);
    }

    /** Threads blocking this request; mate is treated as the caller itself. */
    private Set<Ctx> conflicts(Request q, Ctx mate) {
        Set<Ctx> users = new LinkedHashSet<>();
        for (Res r : q.wants) usersOf(r, users);
        users.remove(q.ctx);
        if (mate != null) users.remove(mate);
        users.removeIf(z -> passable(q, z));
        return users;
    }

    /** True if any running thread uses a resource held by c. */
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

    /** Defer ordinary steps during a pending park so the park does not wait on its own chunk work. */
    public static final boolean PARK_FIRST = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.parkFirst")));

    private static boolean stepBlocks(Region r) {
        return r.serverWants != 0 && !(PARK_FIRST && r.parkWanted && r.ticking);
    }

    /** Ordered STOP: behind-schedule regions park first unless a window STOP asks all at once. */
    private boolean mustPark(Region r) {
        return stopWanted > 0 && (windowStopWanted || r.behind || !behindRunning());
    }

    /** Region.wanted bits for STOP, ENTER, and Server-thread step demand. */
    public static final int WANT_STOP = 1, WANT_ENTER = 2, WANT_STEP = 4, WANT_ANY = WANT_STOP | WANT_ENTER | WANT_STEP;
    private boolean stopMarked;
    public long yields;
    private volatile boolean stepsDeferred;

    /** Server thread: true while queued steps are deferred so yieldUnit will not park regions
     * behind an unserviced WANT_STEP. Synchronized so yieldUnit sees this atomically. */
    public synchronized void stepsDeferred(boolean on) {
        stepsDeferred = on;
    }

    public boolean stepsDeferred() {
        return stepsDeferred;
    }

    private int wantedNow(Region r, boolean stop) {
        return (stop ? WANT_STOP : 0) | (r.enterWants != 0 ? WANT_ENTER : 0) | (stepBlocks(r) ? WANT_STEP : 0);
    }

    private void want(Region r) {
        int w = wantedNow(r, mustPark(r));
        if (r.wanted != w) r.wanted = w;
    }

    /** Under the lock: recompute WANT_STOP bits across all regions while a STOP is active. */
    private void refreshStop() {
        boolean any = stopWanted > 0;
        if (!any && !stopMarked) return;
        boolean behindRuns = any && !windowStopWanted && behindRunning();
        for (Region r : regions) {
            int w = wantedNow(r, any && (windowStopWanted || r.behind || !behindRuns));
            if (r.wanted != w) r.wanted = w;
        }
        stopMarked = any;
    }

    /** Unlocked check on the running thread: false if held resources forbid yielding. */
    public static boolean mayYield(Ctx c) {
        for (int i = 0, n = c.held.size(); i < n; i++) {
            Res x;
            try {
                x = c.held.get(i);
            } catch (IndexOutOfBoundsException e) {
                return true;
            }
            if (x instanceof Region || x instanceof Lane l && l.shortHold) continue;
            return false;
        }
        return true;
    }

    /** Recheck demand under the gate lock and yield at an item boundary, releasing entered
     * regions and short lanes. Never yields while holding STOP, unit-long lanes, or on Server. */
    public boolean yieldUnit(Ctx c, int causes) {
        Region r;
        Request q;
        synchronized (this) {
            r = c.own;
            if (r == null || !c.inUnit || c.waiting != null || c.server) return false;
            int w = wantedNow(r, mustPark(r));
            if (r.wanted != w) r.wanted = w;
            if ((w & causes) == 0) return false;
            if ((w & WANT_STEP) != 0 && stepsDeferred) return false;
            for (int i = 0, n = c.held.size(); i < n; i++) {
                Res x = c.held.get(i);
                if (x instanceof Region || x instanceof Lane l && l.shortHold) continue;
                return false;
            }
            releaseAll(c);
            c.inUnit = false;
            yields++;
            // The wanter stays counted until granted, so this OWN request cannot cut ahead of it.
            q = new Request(Kind.OWN, c, new Res[] {r}, ++seq);
            register(c, q);
        }
        awaitRegistered(c, q);
        synchronized (this) {
            c.inUnit = true;
        }
        return true;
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

    void changed() {
        wakeAll();
    }

    /** True while the Server thread is in a wait loop; gate changes then unpark it.
     * Outside loops, it is only unparked when a queued step waits for a region. */
    public volatile boolean serverWaits;

    private void wakeAll() {
        refreshStop();
        for (Ctx z : waiting) {
            z.woken = true;
            LockSupport.unpark(z.thread);
        }
        Thread s = server.thread;
        if (s != Thread.currentThread() && (serverWaits || stepWaits())) LockSupport.unpark(s);
    }

    private boolean stepWaits() {
        for (Region r : regions) if (r.serverWants > 0) return true;
        return false;
    }

    private void await(Ctx c, Request q) {
        synchronized (this) {
            register(c, q);
        }
        awaitRegistered(c, q);
    }

    private void register(Ctx c, Request q) {
        c.waiting = q;
        c.lending = q.kind == Kind.CHUNK;
        waiting.add(c);
        waits++;
        wakeAll();
    }

    private void awaitRegistered(Ctx c, Request q) {
        boolean first = true;
        int k = q.kind.ordinal();
        long last = System.nanoTime();
        boolean byServer = false, byWindow = false;
        int why = -1;
        while (true) {
            long now = System.nanoTime();
            long dt = now - last;
            c.waitNs[k] += dt;
            if (byServer) c.waitServerNs[k] += dt;
            if (byWindow) c.windowHeldNs += dt;
            if (why >= 0) c.ownWhyNs[why] += dt;
            if (dt > 0 && q.kind == Kind.LANE && q.wants.length > 0 && q.wants[0] instanceof Lane l)
                laneWaitNs.computeIfAbsent(l.name, x -> new java.util.concurrent.atomic.AtomicLong()).addAndGet(dt);
            last = now;
            synchronized (this) {
                byServer = !server.held.isEmpty() && !server.held.contains(stop);
                byWindow = windowStopHeld();
                if (q.kind == Kind.OWN) {
                    Region r = (Region) q.wants[0];
                    why = mustPark(r) ? 0 : stepBlocks(r) ? 1 : r.enterWants != 0 ? 2 : !conflicts(q).isEmpty() ? 3 : 4;
                }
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


    /** Wait-graph edges for cycle detection; chunk waits include all older steps of the section. */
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
            wait = steps.queued(q.section);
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

    /** Breaks a wait cycle by letting its oldest request pass the next waiter. */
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


    /** Starts a region tick; returns false if the region must park instead. */
    public synchronized boolean beginTick(Ctx c, Region r) {
        if (r.parkWanted || r.retired || holdAll || r.frozen()) {
            wakeAll();
            return false;
        }
        if (r.ticking) throw new IllegalStateException(r + " ticks twice");
        r.ticking = true;
        want(r);
        c.own = r;
        c.thread = Thread.currentThread();
        return true;
    }

    public synchronized void endTick(Ctx c) {
        if (!c.held.isEmpty() || c.inUnit) throw new IllegalStateException(c + " ends a tick holding " + c.held);
        if (c.own.parkWanted) lastParkAt = System.nanoTime();
        if (!c.own.failing) endedTicks++;
        c.own.ticking = false;
        c.own.failing = false;
        want(c.own);
        c.own = null;
        wakeAll();
    }

    /** Starts a unit for the own region with required lanes; holds nothing while waiting. */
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

    /** Non-blocking beginUnit for a region tick running inline on the Server thread. */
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

    /** Ends the unit and releases all held regions, STOP, and lanes. */
    public synchronized void endUnit(Ctx c) {
        releaseAll(c);
        c.inUnit = false;
        wakeAll();
    }

    /** endUnit for a failed unit: marks the region failing under the same lock so no window STOP
     * can be granted before endTick publishes the failure. */
    public synchronized void endUnitFailed(Ctx c) {
        if (c.own != null) c.own.failing = true;
        endUnit(c);
    }

    /** Marks a region failing after a throw between units and waits for any granted window STOP
     * to release so failure handling never runs concurrently with a window body. */
    public void failing(Ctx c) {
        while (true) {
            synchronized (this) {
                if (c.own != null) c.own.failing = true;
                if (!windowStopGranted()) return;
            }
            LockSupport.parkNanos(this, PARK_NS);
        }
    }

    private boolean windowStopHeld() {
        return windowStopWanted || windowStopGranted();
    }

    private boolean windowStopGranted() {
        return holdAll && server.held.contains(stop);
    }

    /** Enters a foreign region until unit end; caller must re-check ownership afterwards. */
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
            want(r);
        }
        try {
            await(c, q);
        } finally {
            synchronized (this) {
                r.enterWants--;
                want(r);
                wakeAll();
            }
        }
    }

    /** Releases a region entered before it was retired. */
    public synchronized void leave(Ctx c, Region r) {
        if (c.own == r && c.inUnit) return;
        r.holders.remove(c);
        c.held.remove(r);
        wakeAll();
    }

    public synchronized boolean holdsStop(Ctx c) {
        return c.held.contains(stop);
    }

    /** Acquires STOP until unit end (pinning any task-scoped STOP already held). */
    public void stopAll(Ctx c) {
        stop(c, true);
    }

    /** Acquires STOP for a single server task; returns true if the caller must call endTaskStop. */
    public boolean stopForTask(Ctx c) {
        synchronized (this) {
            if (c.held.contains(stop)) return false;
            c.stopPinned = false;
        }
        stop(c, false);
        return true;
    }

    /** Releases a task-scoped STOP unless pinStop or stopAll pinned it for the unit. */
    public synchronized void endTaskStop(Ctx c) {
        if (c.stopPinned || !stop.holders.remove(c)) return;
        c.held.remove(stop);
        wakeAll();
    }

    /** Pins a held STOP until unit end so state read under it stays protected. */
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

    /** Server thread: acquires a saved-data lane inside a step body, passing waiting holders
     * while serving other steps. Returns false outside a step body. */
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
            serverWaits = true;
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

    public synchronized boolean laneHeld(Lane lane) {
        return !lane.holders.isEmpty();
    }

    public Res stopRes() {
        return stop;
    }

    public void lane(Ctx c, Lane lane) {
        lane(c, lane, false);
    }

    /** Acquires a lane; scoped lanes are released on method return and skip round-robin
     * queueing and short-lane slice tracking. */
    public void lane(Ctx c, Lane lane, boolean scoped) {
        Request q;
        synchronized (this) {
            if (lane.holders.contains(c)) return;
            if (lane.holders.isEmpty() && (scoped || !lane.shortHold || lane.waiters == 0) && !resumeBlocked(c)) {
                ++seq;
                lane.holders.add(c);
                c.held.add(lane);
                if (lane.shortHold && !scoped) shortTaken(c);
                return;
            }
            q = new Request(Kind.LANE, c, new Res[] {lane}, ++seq);
            // Queue behind existing waiters for short lanes so they rotate fairly.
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

    private static void shortTaken(Ctx c) {
        if (!c.shortLanes) {
            c.shortLanes = true;
            c.shortSince = System.nanoTime();
        }
    }

    /** Unlocked hint: true when short lanes have been held for slice ns and another thread waits. */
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

    /** Releases short lanes at an entity/block-entity/scheduled tick boundary; caller's thread only. */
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

    /** Releases scoped lanes on method return if releaseGen still matches (no intervening
     * short or unit release). Caller's thread only. */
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
            // Only wake waiters that can proceed from these lanes, avoiding unnecessary Server/waiter churn.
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

    private volatile Lane serverWantsLane;

    public long scopedReleases;

    /** True if any worker is lending while waiting for the server chunk executor. */
    public synchronized boolean hasChunkWaiter() {
        for (Ctx c : waiting) if (c.lending) return true;
        return false;
    }

    /** Waits for a server chunk step, lending all held resources to Server chunk steps. */
    public void awaitChunk(Ctx c, Step step) {
        Request q;
        synchronized (this) {
            q = new Request(Kind.CHUNK, c, new Res[0], ++seq);
            q.step = step;
            step.forWaiter = q;
            step.asServer = new Request(Kind.STEP, server, stepWants(step), q.seq);
        }
        // Queue before waiting so cycle detection sees this step.
        steps.add(step);
        await(c, q);
    }

    /** Lends held resources to Server chunk steps while waiting on an off-thread chunk load. */
    public <T> T lend(Ctx c, long section, java.util.function.Supplier<T> call) {
        return lend(c, section, null, Step.ANY_CHUNK, call);
    }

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

    /** Requests tick-end parking for the window (behind-schedule regions first unless all is true). */
    public synchronized boolean windowPark(boolean all) {
        boolean behindTicking = false;
        if (!all) {
            for (Region r : regions) {
                if (!r.behind) continue;
                if (!r.parkWanted) {
                    r.parkWanted = true;
                    want(r);
                    wakeAll();
                }
                if (r.ticking) behindTicking = true;
            }
            if (behindTicking) return false;
        }
        for (Region r : regions) {
            r.parkWanted = true;
            want(r);
        }
        wakeAll();
        return true;
    }

    /** Takes all regions once every region is parked at tick end, starting the window. */
    public synchronized boolean tryTakeAll() {
        for (Region r : regions) if (r.ticking || !r.parkWanted) return false;
        Request q = new Request(Kind.TAKE, server, regions.toArray(new Res[0]), 0);
        if (!conflicts(q).isEmpty()) return false;
        take(server, q.wants);
        holdAll = true;
        return true;
    }

    public synchronized void releaseWindow() {
        releaseWindow(List.of());
    }

    /** Ends the window, keeping keepParked regions marked to park at their next tick end. */
    public synchronized void releaseWindow(Collection<Region> keepParked) {
        releaseAll(server);
        holdAll = false;
        for (Region r : regions) {
            r.parkWanted = keepParked.contains(r) && !r.retired;
            want(r);
        }
        wakeAll();
    }

    /** Releases non-reserved regions during a chunk wait while keeping swept areas held and parked. */
    public synchronized void releaseForChunkWait(Set<Region> keep) {
        if (!holdAll || serverStepDepth != 0 || server.held.contains(stop))
            throw new IllegalStateException("chunk wait outside a full park");
        for (java.util.Iterator<Res> it = server.held.iterator(); it.hasNext();) {
            Res res = it.next();
            if (res instanceof Region r && keep.contains(r)) continue;
            res.holders.remove(server);
            it.remove();
        }
        server.releaseGen++;
        holdAll = false;
        for (Region r : regions) {
            r.parkWanted = keep.contains(r) && !r.retired;
            want(r);
        }
        wakeAll();
    }

    /** Requests all regions to park before releasing Server holds after a chunk wait. */
    public synchronized void reparkAfterChunkWait() {
        windowPark(true);
        releaseAll(server);
        wakeAll();
    }

    /** Unlocked hint: true while the window holds all regions and blocks new ticks. */
    public boolean holdsAll() {
        return holdAll;
    }

    public synchronized List<Region> regionsNow() {
        return new ArrayList<>(regions);
    }


    void prepare(Step s) {
        if (s.asServer == null) s.asServer = new Request(Kind.STEP, server, stepWants(s), ++seq);
    }

    private Res[] stepWants(Step s) {
        Region r = s.owner.get();
        return s.lane == null ? new Res[] {r} : new Res[] {r, s.lane};
    }

    /** Runs a chunk step if its region and lane are free; otherwise queues demand on the region. */
    public boolean tryStep(Step s) {
        return tryStep(s, null);
    }

    /** Like tryStep(Step), treating mate (inline Server region tick) as passable. */
    public boolean tryStep(Step s, Ctx mate) {
        List<Res> taken;
        synchronized (this) {
            if (s.running) return false;
            prepare(s);
            s.asServer.wants = stepWants(s);
            Region r = (Region) s.asServer.wants[0];
            if (s.wanting != null && s.wanting != r) {
                s.wanting.serverWants--;
                want(s.wanting);
                s.wanting = null;
                wakeAll();
            }
            if (!conflicts(s.asServer, mate).isEmpty()) {
                if (s.wanting == null) {
                    s.wanting = r;
                    r.serverWants++;
                    want(r);
                }
                return false;
            }
            if (s.wanting != null) {
                s.wanting.serverWants--;
                want(s.wanting);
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
                while (serverLanes.size() > laneMark) {
                    Lane l = serverLanes.remove(serverLanes.size() - 1);
                    l.holders.remove(server);
                    server.held.remove(l);
                }
                // Release only resources taken by this step; Server may hold others for land changes.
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

    /** Requests all regions to stop at their next safe point. */
    public synchronized void wantStop() {
        if (serverStop != null) return;
        serverStop = new Request(Kind.STOP, server, new Res[] {stop}, ++seq);
        stopWanted++;
        wakeAll();
    }

    /** Non-blocking STOP acquisition for the Server thread. */
    public synchronized boolean tryStop() {
        if (serverStop == null) throw new IllegalStateException("wantStop first");
        if (!conflicts(serverStop).isEmpty()) return false;
        take(server, serverStop.wants);
        serverStop = null;
        stopWanted--;
        refreshStop();
        return true;
    }

    /** Requests tick-end parking for the given regions (merge, split, fold). */
    public synchronized void wantPark(Collection<Region> rs) {
        for (Region r : rs) {
            r.parkWanted = true;
            want(r);
        }
        wakeAll();
    }

    /** Non-blocking take of regions once all are parked at tick end. */
    public synchronized boolean tryTake(Collection<Region> rs) {
        Request q = new Request(Kind.TAKE, server, rs.toArray(new Res[0]), 0);
        for (Region r : rs) if (r.ticking || !r.parkWanted) return false;
        if (!conflicts(q).isEmpty()) return false;
        take(server, q.wants);
        return true;
    }

    public synchronized void unpark(Collection<Region> rs) {
        for (Region r : rs) {
            r.parkWanted = false;
            want(r);
        }
        wakeAll();
    }

    private boolean windowStopWanted;

    /** Requests every region to stop at its next safe point for the window (after windowPark(true)). */
    public synchronized void wantWindowStop() {
        if (serverStop != null) return;
        serverStop = new Request(Kind.STOP, server, new Res[] {stop}, ++seq);
        stopWanted++;
        windowStopWanted = true;
        wakeAll();
    }

    /** Non-blocking window STOP acquisition; returns regions stopped mid-tick, or null if
     * not yet grantable. Holds all regions until releaseWindow. */
    public synchronized List<Region> tryStopWindow() {
        if (serverStop == null) throw new IllegalStateException("wantWindowStop first");
        if (!conflicts(serverStop).isEmpty()) return null;
        // Never stop a failing region mid-tick; wait for its endTick so the failure is observed first.
        for (Region r : regions) if (r.failing) return null;
        take(server, serverStop.wants);
        serverStop = null;
        stopWanted--;
        windowStopWanted = false;
        holdAll = true;
        List<Region> mid = new ArrayList<>();
        for (Region r : regions) if (r.ticking) mid.add(r);
        refreshStop();
        return mid;
    }

    /** Withdraws a pending window STOP request. */
    public synchronized void cancelWindowStop() {
        if (serverStop == null || !windowStopWanted) return;
        serverStop = null;
        stopWanted--;
        windowStopWanted = false;
        wakeAll();
    }

    /** Releases window STOP while keeping holdAll so mid-tick regions finish and park at tick end. */
    public synchronized void stopToPark() {
        if (stop.holders.remove(server)) server.held.remove(stop);
        holdAll = true;
        for (Region r : regions) {
            r.parkWanted = true;
            want(r);
        }
        wakeAll();
    }

    public synchronized boolean inStep() {
        return serverStepDepth > 0;
    }

    public synchronized boolean ticking(Region r) {
        return r.ticking;
    }

    public synchronized Set<Res> serverHeld() {
        return new HashSet<>(server.held);
    }

    public synchronized void releaseServerExcept(Set<Res> keep) {
        for (java.util.Iterator<Res> it = server.held.iterator(); it.hasNext();) {
            Res r = it.next();
            if (keep != null && keep.contains(r)) continue;
            r.holders.remove(server);
            it.remove();
        }
        wakeAll();
    }

    public synchronized void releaseServer() {
        releaseAll(server);
        wakeAll();
    }

    /** True if c is running and currently holds or covers r. */
    public synchronized boolean mayTouch(Ctx c, Res r) {
        return c.waiting == null && uses(c, r);
    }

    /** Server thread only, unlocked: true if Server or its inline mate holds r or STOP.
     * Safe because only the Server thread mutates these held lists. */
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

    public synchronized boolean parkPending(Region r) {
        return r.parkWanted && r.ticking;
    }

    public synchronized boolean isParked(Region r) {
        return r.parkWanted && !r.ticking;
    }

    /** Summarizes one thread's gate state and blockers for stall reports. */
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

    /** Summarizes all waiting threads and their blockers for hang reports. */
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
