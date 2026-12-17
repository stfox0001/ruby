package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/**
 * No deadlock in random orders of ENTER, STOP, lane and chunk wait, including chunk loads under STOP, under ENTER and under a lane, with
 * 20 regions on 14 threads, windows of the Server thread and regions parked at tick end as for merges.
 */
final class GateTest {
    /** Region ticks a run must reach. */
    static final long TICKS = 1000;

    enum Mix {
        // Weights of ENTER, STOP, LANE, CHUNK.
        EVEN(3, 1, 2, 2), STOPS(2, 4, 1, 3), CHUNKS(2, 1, 1, 6), ENTERS(6, 1, 2, 2);

        final int[] w;

        Mix(int... w) {
            this.w = w;
        }
    }

    private GateTest() {}

    static void run(long seed, int regionCount, int threads, int seconds, Mix mix) {
        Sim sim = new Sim(seed, 1_000_000);
        Land land = sim.land;
        for (int i = 0; i < regionCount; i++) land.add(Land.key(i * 10, 0));
        List<Region> regions = land.regions();
        check(regions.size() == regionCount, "gate test has " + regionCount + " regions");
        sim.setRegions(regions);
        Gate.Lane[] lanes = {new Gate.Lane("a"), new Gate.Lane("b"), new Gate.Lane("c")};
        AtomicLong enters = new AtomicLong(), stops = new AtomicLong(), laneTakes = new AtomicLong(), chunks = new AtomicLong();
        AtomicLong chunkUnderStop = new AtomicLong(), chunkUnderEnter = new AtomicLong(), chunkUnderLane = new AtomicLong(), chunkInVoid = new AtomicLong(),
            chunkLaneStep = new AtomicLong(), yields = new AtomicLong(), badYields = new AtomicLong();
        int total = mix.w[0] + mix.w[1] + mix.w[2] + mix.w[3];

        sim.start(threads, (c, own, random) -> {
            int n = 1 + random.nextInt(4);
            for (int u = 0; u < n; u++) {
                Gate.Lane[] first = random.nextInt(4) == 0 ? new Gate.Lane[] {lanes[random.nextInt(lanes.length)]} : new Gate.Lane[0];
                sim.gate.beginUnit(c, first);
                try {
                    sim.touch(c, own, random);
                    for (Gate.Lane l : first) sim.touch(c, l, random);
                    int actions = random.nextInt(4);
                    for (int a = 0; a < actions; a++) {
                        // At an item end: when the region is wanted the unit may be given back and begun again (Gate.yieldUnit);
                        // afterwards only the own region is held (entered regions went back), and the region can be touched again.
                        if (own.wanted != 0 && sim.gate.yieldUnit(c, Gate.WANT_ANY)) {
                            yields.incrementAndGet();
                            if (!c.inUnit || c.held.size() != 1 || c.held.get(0) != own) badYields.incrementAndGet();
                            sim.touch(c, own, random);
                        }
                        int pick = random.nextInt(total);
                        if (pick < mix.w[0]) {
                            Region t = regions.get(random.nextInt(regions.size()));
                            sim.gate.enter(c, t);
                            sim.touch(c, t, random);
                            enters.incrementAndGet();
                        } else if (pick < mix.w[0] + mix.w[1]) {
                            // Some STOPs are for one server task run in place: given back when the task returns, unless held before or
                            // pinned by a unit-long stopAll inside the task (saved data, dimension, command).
                            boolean task = random.nextInt(3) == 0;
                            boolean fresh = task && sim.gate.stopForTask(c);
                            if (!task) sim.gate.stopAll(c);
                            for (int k = 0; k < 2; k++) sim.touch(c, regions.get(random.nextInt(regions.size())), random);
                            boolean pinned = task && random.nextInt(4) == 0;
                            if (pinned) sim.gate.stopAll(c);
                            if (fresh) {
                                sim.gate.endTaskStop(c);
                                check(c.holdsStop() == pinned && c.held.contains(own), "gate scoped STOP: only an unpinned task STOP is given back");
                                sim.touch(c, own, random);
                            }
                            stops.incrementAndGet();
                        } else if (pick < mix.w[0] + mix.w[1] + mix.w[2]) {
                            Gate.Lane l = lanes[random.nextInt(lanes.length)];
                            sim.gate.lane(c, l);
                            sim.touch(c, l, random);
                            laneTakes.incrementAndGet();
                        } else {
                            // A chunk of the own region, of an entered or other region, or one without land (VOID).
                            int where = random.nextInt(4);
                            long section;
                            if (where == 0) section = Land.key(regions.indexOf(own) * 10, 0);
                            else if (where == 1 && c.held.size() > 1) section = sectionOfHeld(c, regions, random);
                            else if (where == 2) section = Land.key(1000 + random.nextInt(5), 0);
                            else section = Land.key(random.nextInt(regions.size()) * 10, 0);
                            Gate.Lane stepLane = random.nextInt(4) == 0 ? lanes[random.nextInt(lanes.length)] : null;
                            boolean underStop = c.holdsStop(), underEnter = false, underLane = false;
                            for (Gate.Res r : c.held) {
                                if (r instanceof Region && r != own) underEnter = true;
                                if (r instanceof Gate.Lane) underLane = true;
                            }
                            Gate.Step step = new Gate.Step(section, () -> land.owner(section), stepLane, () -> {
                                sim.touch(sim.gate.server, land.owner(section), random);
                                if (stepLane != null) sim.touch(sim.gate.server, stepLane, random);
                            });
                            sim.gate.awaitChunk(c, step);
                            check(step.done, "chunk step done before the waiter goes on");
                            chunks.incrementAndGet();
                            if (underStop) chunkUnderStop.incrementAndGet();
                            if (underEnter) chunkUnderEnter.incrementAndGet();
                            if (underLane) chunkUnderLane.incrementAndGet();
                            if (stepLane != null) chunkLaneStep.incrementAndGet();
                            if (land.owner(section) == land.VOID) chunkInVoid.incrementAndGet();
                        }
                    }
                } finally {
                    sim.gate.endUnit(c);
                    sim.units.incrementAndGet();
                }
            }
        });

        Random random = new Random(seed);
        // The run lasts 'seconds' as before. If the regions have not ticked enough for the check below by then and the machine was busy
        // (LoadClock at least BUSY times slower, decided once at that point), it goes on until they have, since a starved Server thread
        // holding a window stops every region; never longer than 20 times 'seconds'.
        long loadStart = LoadClock.now(), wallStart = System.nanoTime();
        long end = wallStart + seconds * 1_000_000_000L, wallEnd = wallStart + 20L * seconds * 1_000_000_000L;
        long nextWindow = 0, nextTake = 0;
        long takes = 0;
        Boolean busy = null;
        while (!sim.stopping && System.nanoTime() < wallEnd) {
            if (System.nanoTime() >= end) {
                if (sim.ticks.get() > TICKS) break;
                if (busy == null) busy = LoadClock.ratio(wallStart, loadStart) >= LoadClock.BUSY;
                if (!busy) break;
            }
            sim.steps.poll(sim.gate);
            long now = System.nanoTime();
            if (now >= nextWindow) {
                sim.window();
                nextWindow = now + 1_000_000;
            }
            if (now >= nextTake) {
                // Like a merge: two regions park at tick end and the Server thread holds them.
                List<Region> two = new ArrayList<>(List.of(regions.get(random.nextInt(regions.size())), regions.get(random.nextInt(regions.size()))));
                if (two.get(0) == two.get(1)) two.remove(1);
                sim.gate.wantPark(two);
                while (!sim.gate.tryTake(two)) sim.serve();
                for (Region r : two) sim.touch(sim.gate.server, r, random);
                sim.gate.releaseServer();
                sim.gate.unpark(two);
                takes++;
                nextTake = now + 5_000_000;
            }
            sim.watchdog();
            java.util.concurrent.locks.LockSupport.parkNanos(50_000);
        }
        String slowdown = LoadClock.slowdown(wallStart, loadStart);
        sim.stop();
        System.out.printf("gate seed=%d mix=%s regions=%d threads=%d %ds (wall/load %s): %s enters=%d stops=%d lanes=%d chunks=%d chunkUnderStop=%d chunkUnderEnter=%d chunkUnderLane=%d chunkStepWithLane=%d chunkInVoid=%d serverTakes=%d yields=%d%n",
            seed, mix, regionCount, threads, seconds, slowdown, sim.counters(), enters.get(), stops.get(), laneTakes.get(), chunks.get(), chunkUnderStop.get(), chunkUnderEnter.get(),
            chunkUnderLane.get(), chunkLaneStep.get(), chunkInVoid.get(), takes, yields.get());
        if (sim.firstViolation != null) System.out.println("  first violation: " + sim.firstViolation);
        if (sim.firstOverlap != null) System.out.println("  first overlap: " + sim.firstOverlap);
        if (!sim.gate.lastCircle.isEmpty()) System.out.println("  last circle: " + sim.gate.lastCircle);
        check(sim.violations.get() == 0, "gate " + mix + " seed " + seed + ": no touch without right");
        check(sim.overlaps.get() == 0, "gate " + mix + " seed " + seed + ": never two threads in one region or lane");
        check(chunkUnderStop.get() > 0 && chunkUnderEnter.get() > 0 && chunkUnderLane.get() > 0, "gate " + mix + " seed " + seed + ": chunk waits under STOP, ENTER and lane happened");
        check(yields.get() > 0 && badYields.get() == 0, "gate " + mix + " seed " + seed + ": item yields happened, each holding only the own region after");
        boolean starved = busy != null && busy && sim.ticks.get() <= TICKS;
        if (starved) System.out.println("  starved: the machine was busy and the run reached its wall limit; throughput not judged");
        check(starved || sim.ticks.get() > TICKS, "gate " + mix + " seed " + seed + ": regions ticked");
    }

    /** A step whose body polls the steps again (managedBlock -> pollTask) runs once; the step queued behind it runs inside it, once. */
    static void nested() {
        Sim sim = new Sim(1, 1_000_000);
        long section = Land.key(0, 0);
        sim.land.add(section);
        int[] outerRuns = {0}, laterRuns = {0}, innerRan = {-1};
        boolean[] laterInside = {false}, refused = {false};
        Gate.Step later = new Gate.Step(section, () -> sim.land.owner(section), null, () -> laterRuns[0]++);
        Gate.Step[] outer = new Gate.Step[1];
        outer[0] = new Gate.Step(section, () -> sim.land.owner(section), null, () -> {
            if (++outerRuns[0] > 1) return; // without the fix the nested poll would run this again, endlessly
            innerRan[0] = sim.steps.poll(sim.gate);
            refused[0] = !sim.gate.tryStep(outer[0]);
            laterInside[0] = laterRuns[0] == 1;
        });
        sim.steps.add(outer[0]);
        sim.steps.add(later);
        int ran = sim.steps.poll(sim.gate);
        System.out.printf("gate nested poll: outerRuns=%d laterRuns=%d innerRan=%d ran=%d%n", outerRuns[0], laterRuns[0], innerRan[0], ran);
        check(outerRuns[0] == 1 && refused[0], "gate nested poll: a running step does not run again");
        check(laterRuns[0] == 1 && laterInside[0] && innerRan[0] == 1, "gate nested poll: the step behind a running one runs inside it, once");
        check(ran == 1 && outer[0].done && later.done && sim.steps.pending() == 0, "gate nested poll: both steps done and out of the queue");
    }

    /**
     * A STOP taken for one server task (stopForTask) is given back when the task returns (endTaskStop): other regions may begin units
     * again while the unit keeps its own region. A STOP held before the task, or one a stopAll inside the task pinned, stays until the unit
     * ends; the pin ends with the unit.
     */
    static void scopedStop() {
        Sim sim = new Sim(1, 1_000_000);
        long sa = Land.key(0, 0), sb = Land.key(10, 0);
        sim.land.add(sa);
        sim.land.add(sb);
        Region a = sim.land.owner(sa), b = sim.land.owner(sb);
        Gate gate = sim.gate;
        Ctx ca = new Ctx("A", false), cb = new Ctx("B", false);
        check(a != b && gate.beginTick(ca, a) && gate.beginTick(cb, b), "gate scoped stop: two regions tick");
        gate.beginUnit(ca);
        boolean fresh = gate.stopForTask(ca);
        boolean blocked = fresh && !gate.tryBeginUnit(cb) && gate.mayTouch(ca, b);
        boolean inner = !gate.stopForTask(ca); // a task inside the task: the STOP was held before it
        gate.endTaskStop(ca);
        boolean kept = gate.mayTouch(ca, a) && !gate.mayTouch(ca, b) && !ca.holdsStop();
        boolean bRuns = gate.tryBeginUnit(cb);
        gate.endUnit(cb);
        boolean fresh2 = gate.stopForTask(ca);
        gate.stopAll(ca); // unit-long stopAll inside the task (saved data, dimension, command)
        gate.endTaskStop(ca);
        boolean pinned = fresh2 && ca.holdsStop() && gate.mayTouch(ca, b) && !gate.tryBeginUnit(cb);
        boolean before = !gate.stopForTask(ca) && ca.holdsStop(); // a later task under a STOP held before: not its own
        gate.endUnit(ca);
        boolean gone = !ca.holdsStop() && gate.tryBeginUnit(cb);
        gate.endUnit(cb);
        gate.beginUnit(ca);
        boolean fresh3 = gate.stopForTask(ca);
        gate.endTaskStop(ca);
        boolean unpinned = fresh3 && !ca.holdsStop() && gate.tryBeginUnit(cb);
        gate.endUnit(cb);
        gate.endUnit(ca);
        gate.endTick(ca);
        gate.endTick(cb);
        System.out.printf("gate scoped stop: blocked=%b inner=%b kept=%b bRuns=%b pinned=%b before=%b gone=%b unpinned=%b%n", blocked, inner, kept, bRuns,
            pinned, before, gone, unpinned);
        check(blocked && inner, "gate scoped stop: while the task STOP is held no other region begins a unit");
        check(kept && bRuns, "gate scoped stop: endTaskStop gives back only the STOP and other regions go on");
        check(pinned && before && gone, "gate scoped stop: a STOP pinned inside the task or held before stays until the unit ends");
        check(unpinned, "gate scoped stop: the pin ends with the unit");
    }

    /**
     * the report "Server region thread 1 waits STOP#118765 of Server region thread 1 for [STOP] holding [region 1]
     * blocked by STOP#118765[Server region thread 14]". A thread that holds its own region and an entered one asks for the STOP while another
     * region thread is in a unit: it waits only for that other thread (never for itself), the hang report names that thread as the blocker
     * and says what it does, and the STOP is granted as soon as the other unit ends. Then the circle: the STOP waiter's own region is wanted
     * by the thread that keeps the STOP back (it enters it inside its unit); the gate must break that circle instead of hanging.
     */
    static void stopWaitReport() throws InterruptedException {
        Sim sim = new Sim(1, 1_000_000);
        long sa = Land.key(0, 0), sb = Land.key(10, 0), sc = Land.key(20, 0);
        sim.land.add(sa);
        sim.land.add(sb);
        sim.land.add(sc);
        Region a = sim.land.owner(sa), b = sim.land.owner(sb), c = sim.land.owner(sc);
        Gate gate = sim.gate;
        Ctx ca = new Ctx("A", false), cb = new Ctx("B", false);
        check(a != b && b != c && gate.beginTick(ca, a) && gate.beginTick(cb, b), "gate stop report: two regions tick");
        gate.beginUnit(ca);
        gate.enter(ca, c);
        gate.beginUnit(cb);
        Thread ta = new Thread(() -> gate.stopAll(ca), "stop asker");
        ta.start();
        boolean waits = awaitWaiting(ca);
        String report = gate.waits();
        boolean notSelf = !report.contains("blocked by A") && !report.contains("asked by A for");
        boolean names = report.contains("A waits for STOP") && report.contains("blocked by B (runs a unit");
        boolean holds = report.contains("holding [") && report.contains("A waits for STOP") && ca.held.contains(a) && ca.held.contains(c);
        gate.endUnit(cb);
        ta.join(5000);
        boolean granted = !ta.isAlive() && ca.holdsStop() && gate.waits().indexOf("waits for") < 0;
        gate.endUnit(ca);
        // The circle: B is in a unit and enters A's region; A, in a unit, asks for the STOP.
        gate.beginUnit(ca);
        gate.beginUnit(cb);
        Thread tb = new Thread(() -> {
            gate.enter(cb, a);
            gate.endUnit(cb);
        }, "enter asker");
        tb.start();
        boolean bWaits = awaitWaiting(cb);
        Thread ta2 = new Thread(() -> gate.stopAll(ca), "stop asker 2");
        ta2.start();
        ta2.join(5000);
        boolean circle = !ta2.isAlive() && ca.holdsStop();
        gate.endUnit(ca);
        tb.join(5000);
        boolean bDone = !tb.isAlive();
        gate.endTick(ca);
        gate.endTick(cb);
        System.out.printf("gate stop report: waits=%b notSelf=%b names=%b holds=%b granted=%b bWaits=%b circle=%b bDone=%b%n  %s%n", waits, notSelf,
            names, holds, granted, bWaits, circle, bDone, report);
        check(waits && notSelf && names && holds, "gate stop report: the STOP waits only for the other unit and the report names it");
        check(granted, "gate stop report: the STOP is granted when the other unit ends");
        check(bWaits && circle && bDone, "gate stop report: a STOP asked while its own region is wanted by the blocker does not hang");
    }

    /**
     * Safe points inside units: Region.wanted follows ENTER, Server thread steps and the STOP; a unit
     * given back at an item end (Gate.yieldUnit) lets exactly that wanter in before the region's thread goes on, gives back entered
     * regions and short lanes, and is refused while the unit holds the STOP or a unit-long lane, or when nothing wants the region.
     */
    static void yields() throws InterruptedException {
        Sim sim = new Sim(1, 1_000_000);
        long sa = Land.key(0, 0), sb = Land.key(10, 0), sc = Land.key(20, 0);
        sim.land.add(sa);
        sim.land.add(sb);
        sim.land.add(sc);
        Region a = sim.land.owner(sa), b = sim.land.owner(sb), c = sim.land.owner(sc);
        Gate gate = sim.gate;
        Ctx ca = new Ctx("A", false), cb = new Ctx("B", false);
        check(a != b && b != c && gate.beginTick(ca, a) && gate.beginTick(cb, b), "gate yields: two regions tick");

        // Nothing wants A: no yield, nothing given back.
        gate.beginUnit(ca);
        gate.enter(ca, c);
        boolean idle = a.wanted == 0 && !gate.yieldUnit(ca, Gate.WANT_ANY) && ca.held.contains(a) && ca.held.contains(c) && ca.inUnit;

        // ENTER: B (in its unit) enters A; A's yield lets B in, B's unit ends, then A goes on with only its own region (C given back).
        gate.beginUnit(cb);
        boolean[] bRan = {false};
        boolean[] bWasInside = {false};
        Thread tb = new Thread(() -> {
            cb.thread = Thread.currentThread();
            gate.enter(cb, a);
            bWasInside[0] = gate.mayTouch(cb, a) && !gate.mayTouch(ca, a);
            bRan[0] = true;
            gate.endUnit(cb);
        }, "enterer");
        tb.start();
        boolean bWaits = awaitWaiting(cb);
        boolean enterBit = (a.wanted & Gate.WANT_ENTER) != 0;
        ca.thread = Thread.currentThread();
        boolean yielded = gate.yieldUnit(ca, Gate.WANT_ANY);
        tb.join(5000);
        boolean enterServed = yielded && bRan[0] && bWasInside[0] && ca.inUnit && ca.held.size() == 1 && ca.held.get(0) == a && !gate.mayTouch(ca, c);
        boolean enterCleared = a.wanted == 0;

        // A cause not asked for (a scheduled tick run asks only for some): refused, nothing given back.
        gate.beginUnit(cb);
        Thread tb2 = new Thread(() -> {
            cb.thread = Thread.currentThread();
            gate.enter(cb, a);
            gate.endUnit(cb);
        }, "enterer 2");
        tb2.start();
        awaitWaiting(cb);
        boolean causeRefused = !gate.yieldUnit(ca, Gate.WANT_STOP) && ca.held.contains(a);
        // Under a unit-long lane: refused. With only a short lane: yields and the lane goes back.
        Gate.Lane unitLane = new Gate.Lane("unit"), shortLane = new Gate.Lane("short", true);
        gate.lane(ca, unitLane);
        boolean laneRefused = !gate.yieldUnit(ca, Gate.WANT_ANY) && ca.held.contains(unitLane);
        gate.endUnit(ca);
        tb2.join(5000);
        gate.beginUnit(cb);
        gate.beginUnit(ca);
        gate.lane(ca, shortLane);
        Thread tb3 = new Thread(() -> {
            cb.thread = Thread.currentThread();
            gate.enter(cb, a);
            gate.endUnit(cb);
        }, "enterer 3");
        tb3.start();
        awaitWaiting(cb);
        boolean shortYield = gate.yieldUnit(ca, Gate.WANT_ANY) && !ca.held.contains(shortLane) && !gate.laneHeld(shortLane);
        tb3.join(5000);

        // Under the STOP: refused, the STOP stays (a Server thread step for A's land marks A meanwhile and runs after the unit).
        gate.stopAll(ca);
        Gate.Step step0 = new Gate.Step(sa, () -> sim.land.owner(sa), null, () -> {});
        boolean stopRefused = !gate.tryStep(step0) && (a.wanted & Gate.WANT_STEP) != 0 && !gate.yieldUnit(ca, Gate.WANT_ANY) && ca.holdsStop();
        gate.endUnit(ca);
        stopRefused &= gate.tryStep(step0) && a.wanted == 0;

        // STEP: a Server thread step for A's land cannot run while A is in its unit; it marks A, and A's yield lets it run in between.
        gate.beginUnit(ca);
        boolean[] stepRan = {false};
        boolean[] stepInside = {false};
        Gate.Step step = new Gate.Step(sa, () -> sim.land.owner(sa), null, () -> {
            stepRan[0] = true;
            stepInside[0] = gate.mayTouch(gate.server, a);
        });
        boolean stepRefused = !gate.tryStep(step);
        boolean stepBit = (a.wanted & Gate.WANT_STEP) != 0;
        // While the Server thread does not serve steps (mc1211: its chunk part) the yield is refused: A's next unit would wait for the step.
        gate.stepsDeferred(true);
        boolean deferredRefused = gate.stepsDeferred() && !gate.yieldUnit(ca, Gate.WANT_ANY) && ca.inUnit && ca.held.contains(a);
        gate.stepsDeferred(false);
        boolean[] stepYield = {false};
        Thread ta = new Thread(() -> {
            ca.thread = Thread.currentThread();
            stepYield[0] = gate.yieldUnit(ca, Gate.WANT_ANY);
        }, "yielder");
        ta.start();
        boolean stepWaited = awaitWaiting(ca);
        boolean stepGot = gate.tryStep(step);
        ta.join(5000);
        boolean stepServed = stepRefused && stepBit && deferredRefused && stepWaited && stepGot && stepRan[0] && stepInside[0] && stepYield[0] && ca.inUnit && a.wanted == 0;

        // STOP of the Server thread: both regions are marked, both yield, the Server thread gets the STOP, both go on after it.
        gate.beginUnit(cb);
        gate.wantStop();
        boolean stopBits = (a.wanted & Gate.WANT_STOP) != 0 && (b.wanted & Gate.WANT_STOP) != 0;
        boolean[] ya = {false}, yb = {false};
        Thread ya1 = new Thread(() -> {
            ca.thread = Thread.currentThread();
            ya[0] = gate.yieldUnit(ca, Gate.WANT_ANY);
        }, "yielder A");
        Thread yb1 = new Thread(() -> {
            cb.thread = Thread.currentThread();
            yb[0] = gate.yieldUnit(cb, Gate.WANT_ANY);
        }, "yielder B");
        ya1.start();
        yb1.start();
        boolean got = false;
        for (int i = 0; i < 500 && !(got = gate.tryStop()); i++) Thread.sleep(10);
        boolean bothOut = got && ca.waiting != null && cb.waiting != null && gate.mayTouch(gate.server, a) && gate.mayTouch(gate.server, b);
        gate.releaseServer();
        ya1.join(5000);
        yb1.join(5000);
        boolean stopServed = stopBits && got && bothOut && ya[0] && yb[0] && ca.inUnit && cb.inUnit && a.wanted == 0 && b.wanted == 0;
        gate.endUnit(ca);
        gate.endUnit(cb);

        // Ordered STOP: while a region behind schedule still runs a unit, only it is asked; the others keep going until it is out.
        a.behind(gate, true);
        gate.beginUnit(ca);
        gate.beginUnit(cb);
        gate.wantStop();
        boolean orderFirst = (a.wanted & Gate.WANT_STOP) != 0 && (b.wanted & Gate.WANT_STOP) == 0;
        gate.endUnit(ca);
        boolean orderThen = (b.wanted & Gate.WANT_STOP) != 0;
        gate.endUnit(cb);
        boolean stopGot = gate.tryStop();
        gate.releaseServer();
        boolean orderCleared = a.wanted == 0 && b.wanted == 0;
        a.behind(gate, false);

        gate.endTick(ca);
        gate.endTick(cb);
        System.out.printf("gate yields: idle=%b bWaits=%b enterBit=%b enterServed=%b enterCleared=%b causeRefused=%b laneRefused=%b shortYield=%b stopRefused=%b stepServed=%b stopServed=%b order=%b/%b/%b/%b yields=%d%n",
            idle, bWaits, enterBit, enterServed, enterCleared, causeRefused, laneRefused, shortYield, stopRefused, stepServed, stopServed, orderFirst, orderThen,
            stopGot, orderCleared, gate.yields);
        check(idle, "gate yields: no yield when nothing wants the region");
        check(bWaits && enterBit && enterServed && enterCleared, "gate yields: an ENTER gets the region at an item end; entered regions go back; the mark clears");
        check(causeRefused && laneRefused && stopRefused, "gate yields: refused for a cause not asked for, under a unit-long lane and under the STOP");
        check(shortYield, "gate yields: short lanes go back with the yield");
        check(stepServed, "gate yields: a Server thread step runs at an item end (not while steps are deferred)");
        check(stopServed, "gate yields: a STOP of the Server thread gets every region at an item end");
        check(orderFirst && orderThen && stopGot && orderCleared, "gate yields: the ordered STOP marks regions behind schedule first");
    }

    static void fallbackPark() {
        Sim sim = new Sim(1, 1_000_000);
        Gate gate = sim.gate;
        for (int i = 0; i < 3; i++) {
            long key = Land.key(i * 10, 0);
            sim.land.add(key);
        }
        Ctx[] ticks = new Ctx[3];
        for (int i = 0; i < 3; i++) {
            Region r = sim.land.owner(Land.key(i * 10, 0));
            ticks[i] = new Ctx("heavy" + i, false);
            ticks[i].thread = Thread.currentThread();
            r.behind(gate, true);
            check(gate.beginTick(ticks[i], r), "fallback: tick begins");
            gate.beginUnit(ticks[i]);
        }
        for (Ctx tick : ticks) {
            check(!gate.windowPark(false) && !gate.tryTakeAll(), "fallback: wait for every tick");
            check(!gate.yieldUnit(tick, Gate.WANT_ANY), "fallback: no mid-tick yield");
            gate.endUnit(tick);
            gate.endTick(tick);
        }
        check(gate.windowPark(false) && gate.tryTakeAll(), "fallback: full park");
        gate.releaseWindow();
    }

    /**
     * The window STOP with mixed holds. A region at its tick end counts as parked, regions
     * in the middle of their tick (in a unit, at an item end; between units) as stopped; the STOP marks every region at once (no behind-first
     * order); a region inside a no-yield section (a unit-long lane) finishes it first; no region begins a tick while it is held; an owed
     * park keeps a stopped region asked to park after the release; a cancelled STOP leaves nothing behind; and a STOP turns into a full park
     * (stopToPark) when a save needs every tick end.
     */
    static void windowStop() throws InterruptedException {
        Sim sim = new Sim(1, 1_000_000);
        long sa = Land.key(0, 0), sb = Land.key(10, 0), sc = Land.key(20, 0), sd = Land.key(30, 0);
        sim.land.add(sa);
        sim.land.add(sb);
        sim.land.add(sc);
        sim.land.add(sd);
        Region a = sim.land.owner(sa), b = sim.land.owner(sb), c = sim.land.owner(sc), d = sim.land.owner(sd);
        Gate gate = sim.gate;
        Ctx ca = new Ctx("A", false), cb = new Ctx("B", false), cc = new Ctx("C", false), cd = new Ctx("D", false);
        ca.thread = cb.thread = cc.thread = cd.thread = Thread.currentThread();
        check(gate.beginTick(ca, a) && gate.beginTick(cb, b) && gate.beginTick(cd, d), "gate windowStop: three regions tick");
        // A is behind schedule: the window STOP still marks every region at once.
        a.behind(gate, true);
        gate.beginUnit(ca);
        gate.beginUnit(cb);
        // D is between units (ticking, holds nothing). C is idle (at its tick end).
        gate.windowPark(true);
        gate.wantWindowStop();
        boolean bits = (a.wanted & Gate.WANT_STOP) != 0 && (b.wanted & Gate.WANT_STOP) != 0;
        boolean notYet = gate.tryStopWindow() == null;
        // C cannot begin a new tick (asked to park); D's next unit waits for the STOP.
        boolean cRefused = !gate.beginTick(cc, c);
        // B is inside a no-yield section (a unit-long lane): its yield is refused; it ends the unit instead.
        Gate.Lane unitLane = new Gate.Lane("unit");
        gate.lane(cb, unitLane);
        boolean bRefused = !gate.yieldUnit(cb, Gate.WANT_ANY) && cb.held.contains(unitLane);
        boolean[] ya = {false};
        boolean[] dIn = {false};
        Thread tA = new Thread(() -> {
            ca.thread = Thread.currentThread();
            ya[0] = gate.yieldUnit(ca, Gate.WANT_ANY);
        }, "A yields");
        Thread tD = new Thread(() -> {
            cd.thread = Thread.currentThread();
            gate.beginUnit(cd);
            dIn[0] = true;
            gate.endUnit(cd);
        }, "D begins a unit");
        tA.start();
        tD.start();
        boolean waits = awaitWaiting(ca) && awaitWaiting(cd);
        boolean heldBack = gate.tryStopWindow() == null; // B still holds its region inside the lane section
        cb.thread = Thread.currentThread();
        gate.endUnit(cb);
        List<Region> mid = null;
        for (int i = 0; i < 500 && (mid = gate.tryStopWindow()) == null; i++) Thread.sleep(10);
        boolean got = mid != null && mid.size() == 3 && mid.contains(a) && mid.contains(b) && mid.contains(d) && !mid.contains(c);
        boolean held = got && gate.holdsAll() && gate.mayTouch(gate.server, a) && gate.mayTouch(gate.server, c) && !dIn[0] && ca.waiting != null;
        boolean noStart = !gate.beginTick(cc, c);
        // Owed park: A stays asked to park after the release; B and D do not.
        gate.releaseWindow(List.of(a));
        tA.join(5000);
        tD.join(5000);
        boolean released = ya[0] && dIn[0] && a.parkWanted && !b.parkWanted && !d.parkWanted && !gate.holdsAll() && a.wanted == 0 && b.wanted == 0;
        gate.endUnit(ca);
        ca.thread = cd.thread = Thread.currentThread();
        gate.endTick(ca);
        gate.endTick(cb);
        gate.endTick(cd);
        boolean owed = !gate.beginTick(ca, a) && gate.beginTick(cb, b);
        a.behind(gate, false);

        // A cancelled STOP leaves no mark and no wanted STOP.
        gate.wantWindowStop();
        boolean marked = (b.wanted & Gate.WANT_STOP) != 0;
        gate.cancelWindowStop();
        boolean cleared = marked && b.wanted == 0;
        gate.wantStop();
        boolean cancelled = cleared && gate.tryStop() && gate.holdsStop(gate.server);
        gate.releaseServer();

        // STOP to full park: B is stopped mid-tick, the window wants every tick end; B runs to it, then tryTakeAll.
        gate.releaseWindow();
        gate.beginUnit(cb);
        gate.windowPark(true);
        gate.wantWindowStop();
        boolean[] yb = {false};
        Thread tB = new Thread(() -> {
            cb.thread = Thread.currentThread();
            yb[0] = gate.yieldUnit(cb, Gate.WANT_ANY);
            gate.endUnit(cb);
            gate.endTick(cb);
        }, "B yields, then ends its tick");
        tB.start();
        List<Region> mid2 = null;
        for (int i = 0; i < 500 && (mid2 = gate.tryStopWindow()) == null; i++) Thread.sleep(10);
        boolean stopped2 = mid2 != null && mid2.equals(List.of(b));
        boolean notAll = !gate.tryTakeAll();
        gate.stopToPark();
        boolean took = false;
        for (int i = 0; i < 500 && !(took = gate.tryTakeAll()); i++) Thread.sleep(10);
        tB.join(5000);
        boolean upgraded = stopped2 && notAll && took && yb[0] && gate.holdsAll() && !gate.beginTick(cb, b);
        gate.releaseWindow();
        boolean clean = gate.beginTick(cb, b);
        gate.endTick(cb);
        System.out.printf("gate windowStop: bits=%b notYet=%b cRefused=%b bRefused=%b waits=%b heldBack=%b got=%b held=%b noStart=%b released=%b owed=%b cancelled=%b upgraded=%b clean=%b%n",
            bits, notYet, cRefused, bRefused, waits, heldBack, got, held, noStart, released, owed, cancelled, upgraded, clean);
        check(bits && notYet, "gate windowStop: the window STOP marks every region at once, behind or not");
        check(cRefused && noStart, "gate windowStop: no region begins a tick while the STOP is wanted or held");
        check(bRefused && heldBack, "gate windowStop: a region inside a no-yield section finishes it first");
        check(waits && got && held, "gate windowStop: parked (tick end) and stopped (item end, unit start) regions are held together; stopped ones are named");
        check(released && owed, "gate windowStop: the release lets stopped regions go on; an owed park keeps the region parked at its tick end");
        check(cancelled, "gate windowStop: a cancelled STOP leaves nothing behind");
        check(upgraded && clean, "gate windowStop: a STOP turns into a full park when every tick end is needed");
    }

    /**
     * A region whose unit threw is marked failing as it gives the region back (endUnitFailed), and no
     * window STOP is granted until its endTick (the failure is published before it); a throw between units after a STOP was granted waits
     * in Gate.failing until the STOP goes back (stopToPark or releaseWindow); waits caused by the window STOP count in Ctx.windowHeldNs.
     */
    static void failingStop() throws InterruptedException {
        Sim sim = new Sim(1, 1_000_000);
        long sa = Land.key(0, 0), sb = Land.key(10, 0);
        sim.land.add(sa);
        sim.land.add(sb);
        Region a = sim.land.owner(sa), b = sim.land.owner(sb);
        Gate gate = sim.gate;
        Ctx ca = new Ctx("A", false), cb = new Ctx("B", false);
        ca.thread = cb.thread = Thread.currentThread();
        check(gate.beginTick(ca, a) && gate.beginTick(cb, b), "gate failingStop: two regions tick");
        // A's unit throws: the region goes back marked; B is between units. Nobody holds a region, yet the STOP is refused.
        gate.beginUnit(ca);
        gate.endUnitFailed(ca);
        gate.windowPark(true);
        gate.wantWindowStop();
        boolean refused = gate.tryStopWindow() == null;
        gate.failing(ca); // the catch: the STOP is only asked, not granted: returns at once
        boolean refusedAgain = gate.tryStopWindow() == null;
        gate.endTick(ca); // failure published before this in RegionThread.tick
        List<Region> mid = gate.tryStopWindow();
        boolean grantedAfter = mid != null && mid.equals(List.of(b));
        // B throws between units with the STOP granted: its catch waits until the STOP goes back (here an upgrade, stopToPark).
        boolean[] passed = {false};
        Thread tB = new Thread(() -> {
            cb.thread = Thread.currentThread();
            gate.failing(cb);
            passed[0] = true;
            gate.endTick(cb);
        }, "B fails between units");
        tB.start();
        Thread.sleep(50);
        boolean waitedOut = !passed[0];
        gate.stopToPark();
        boolean took = false;
        for (int i = 0; i < 500 && !(took = gate.tryTakeAll()); i++) Thread.sleep(10);
        tB.join(5000);
        boolean upgraded = took && passed[0];
        gate.releaseWindow();
        // A unit start held back by the window STOP counts in windowHeldNs; a later unit with no STOP adds nothing.
        cb.thread = Thread.currentThread();
        boolean clean = gate.beginTick(cb, b);
        gate.windowPark(true);
        gate.wantWindowStop();
        List<Region> mid2 = gate.tryStopWindow();
        long held0 = cb.windowHeldNs;
        Thread tU = new Thread(() -> {
            cb.thread = Thread.currentThread();
            gate.beginUnit(cb);
            gate.endUnit(cb);
        }, "B waits for the STOP");
        tU.start();
        boolean waiting = awaitWaiting(cb);
        Thread.sleep(30);
        gate.releaseWindow();
        tU.join(5000);
        long heldNs = cb.windowHeldNs - held0;
        cb.thread = Thread.currentThread();
        gate.beginUnit(cb);
        gate.endUnit(cb);
        boolean counted = mid2 != null && waiting && heldNs >= 20_000_000L && cb.windowHeldNs - held0 == heldNs;
        gate.endTick(cb);
        System.out.printf("gate failingStop: refused=%b refusedAgain=%b grantedAfter=%b waitedOut=%b upgraded=%b clean=%b counted=%b (%.1f ms)%n",
            refused, refusedAgain, grantedAfter, waitedOut, upgraded, clean, counted, heldNs / 1e6);
        check(refused && refusedAgain && grantedAfter, "gate failingStop: no window STOP between a unit's throw and its tick end");
        check(waitedOut && upgraded, "gate failingStop: a throw between units waits out a granted STOP until it goes back");
        check(clean && counted, "gate failingStop: waits caused by the window STOP count in windowHeldNs");
    }

    private static boolean awaitWaiting(Ctx c) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            if (c.waiting != null) return true;
            Thread.sleep(10);
        }
        return false;
    }

    private static long sectionOfHeld(Ctx c, List<Region> regions, Random random) {
        List<Region> held = new ArrayList<>();
        for (Gate.Res r : c.held) if (r instanceof Region g && g != c.own) held.add(g);
        if (held.isEmpty()) return Land.key(regions.indexOf(c.own) * 10, 0);
        return Land.key(regions.indexOf(held.get(random.nextInt(held.size()))) * 10, 0);
    }
}
