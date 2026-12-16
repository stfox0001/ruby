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
            chunkLaneStep = new AtomicLong();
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
                        int pick = random.nextInt(total);
                        if (pick < mix.w[0]) {
                            Region t = regions.get(random.nextInt(regions.size()));
                            sim.gate.enter(c, t);
                            sim.touch(c, t, random);
                            enters.incrementAndGet();
                        } else if (pick < mix.w[0] + mix.w[1]) {
                            // R5S: some STOPs are for one server task run in place: given back when the task returns, unless held before or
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
        System.out.printf("gate seed=%d mix=%s regions=%d threads=%d %ds (wall/load %s): %s enters=%d stops=%d lanes=%d chunks=%d chunkUnderStop=%d chunkUnderEnter=%d chunkUnderLane=%d chunkStepWithLane=%d chunkInVoid=%d serverTakes=%d%n",
            seed, mix, regionCount, threads, seconds, slowdown, sim.counters(), enters.get(), stops.get(), laneTakes.get(), chunks.get(), chunkUnderStop.get(), chunkUnderEnter.get(),
            chunkUnderLane.get(), chunkLaneStep.get(), chunkInVoid.get(), takes);
        if (sim.firstViolation != null) System.out.println("  first violation: " + sim.firstViolation);
        if (sim.firstOverlap != null) System.out.println("  first overlap: " + sim.firstOverlap);
        if (!sim.gate.lastCircle.isEmpty()) System.out.println("  last circle: " + sim.gate.lastCircle);
        check(sim.violations.get() == 0, "gate " + mix + " seed " + seed + ": no touch without right");
        check(sim.overlaps.get() == 0, "gate " + mix + " seed " + seed + ": never two threads in one region or lane");
        check(chunkUnderStop.get() > 0 && chunkUnderEnter.get() > 0 && chunkUnderLane.get() > 0, "gate " + mix + " seed " + seed + ": chunk waits under STOP, ENTER and lane happened");
        boolean starved = busy != null && busy && sim.ticks.get() <= TICKS;
        if (starved) System.out.println("  starved: the machine was busy and the run reached its wall limit; throughput not judged");
        check(starved || sim.ticks.get() > TICKS, "gate " + mix + " seed " + seed + ": regions ticked");
    }

    /** R6: a step whose body polls the steps again (managedBlock -> pollTask) runs once; the step queued behind it runs inside it, once. */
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
     * R5S: a STOP taken for one server task (stopForTask) is given back when the task returns (endTaskStop): other regions may begin units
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
