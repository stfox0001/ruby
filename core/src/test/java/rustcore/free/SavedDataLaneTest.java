package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * a saved data lane between a region thread and the Server thread's chunk steps (Gate.serverLane).
 * 1. Outside a step body the Server thread takes nothing. 2. Inside a step it waits while a running region holds the lane, and takes it
 * when that region's unit ends; it gives it back when the step ends. 3. A holder that waits in the gate (here: to enter the region of the
 * running step) is passed, so the two never wait for each other for ever.
 */
final class SavedDataLaneTest {
    private static final long HANG_NS = 10_000_000_000L;

    private SavedDataLaneTest() {}

    private static void await(CountDownLatch latch) {
        long end = LoadClock.now() + HANG_NS, wallEnd = System.nanoTime() + LoadClock.WALL_CAP_NS;
        try {
            while (latch.getCount() > 0 && LoadClock.now() < end && System.nanoTime() < wallEnd) latch.await(100, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void run() {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        Land land = new Land(gate, new Clock(1000, 0), () -> {});
        land.add(Land.key(0, 0));
        land.add(Land.key(10, 0));
        List<Region> regions = land.regions();
        check(regions.size() == 2, "saved data lane: two regions");
        Region a = regions.get(0), b = regions.get(1);
        long sectionB = Land.key(10, 0);
        Gate.Lane lane = new Gate.Lane("planet data");

        check(!gate.serverLane(lane, () -> {}), "saved data lane: outside a step the Server thread takes nothing");

        // 2. A running holder: the step waits for its unit to end.
        CountDownLatch held = new CountDownLatch(1);
        AtomicLong unitEnd = new AtomicLong();
        Thread ta = new Thread(() -> {
            Ctx ca = new Ctx("A", false);
            if (!gate.beginTick(ca, a)) return;
            gate.beginUnit(ca);
            try {
                gate.lane(ca, lane);
                held.countDown();
                LockSupport.parkNanos(300_000_000L);
            } finally {
                unitEnd.set(System.nanoTime());
                gate.endUnit(ca);
                gate.endTick(ca);
            }
        }, "lane-A");
        ta.setDaemon(true);
        ta.start();
        await(held);
        AtomicLong took = new AtomicLong();
        AtomicBoolean inStep = new AtomicBoolean();
        Gate.Step step = new Gate.Step(sectionB, () -> b, null, () -> {
            inStep.set(gate.serverLane(lane, () -> steps.poll(gate)));
            took.set(System.nanoTime());
            check(lane.holders.contains(gate.server), "saved data lane: the step holds the lane");
        });
        check(steps.runOrQueue(step, null), "saved data lane: the step ran");
        check(inStep.get(), "saved data lane: inside a step the Server thread took the lane");
        check(unitEnd.get() != 0 && took.get() >= unitEnd.get(), "saved data lane: the step took the lane only after A's unit ended");
        check(lane.holders.isEmpty(), "saved data lane: given back when the step ended");
        check(gate.serverLaneWaits == 1, "saved data lane: one wait counted, " + gate.serverLaneWaits);
        try {
            ta.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // 3. A waiting holder: A holds the lane and waits to enter B, which the Server thread holds for its step.
        CountDownLatch inStep2 = new CountDownLatch(1), aHeld = new CountDownLatch(1);
        AtomicBoolean entered = new AtomicBoolean();
        Thread ta2 = new Thread(() -> {
            Ctx ca = new Ctx("A2", false);
            if (!gate.beginTick(ca, a)) return;
            gate.beginUnit(ca);
            try {
                gate.lane(ca, lane);
                aHeld.countDown();
                await(inStep2);
                gate.enter(ca, b);
                entered.set(true);
            } finally {
                gate.endUnit(ca);
                gate.endTick(ca);
            }
        }, "lane-A2");
        ta2.setDaemon(true);
        ta2.start();
        await(aHeld);
        AtomicBoolean took2 = new AtomicBoolean();
        long passedBefore = gate.serverLanePassed;
        Gate.Step step2 = new Gate.Step(sectionB, () -> b, null, () -> {
            inStep2.countDown();
            // A is about to wait for b (held by this step); the lane is taken once A waits.
            took2.set(gate.serverLane(lane, () -> steps.poll(gate)));
        });
        long t0 = System.nanoTime();
        check(steps.runOrQueue(step2, null), "saved data lane: the second step ran");
        check(took2.get(), "saved data lane: the Server thread passed the holder that waits for its region");
        check(gate.serverLanePassed == passedBefore + 1, "saved data lane: counted as passed");
        check(System.nanoTime() - t0 < 5_000_000_000L, "saved data lane: no wait for ever");
        try {
            ta2.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        check(entered.get() && !ta2.isAlive(), "saved data lane: A entered B after the step and ended; " + gate.waits());
        System.out.printf("saved data lane: waits %d (%.0f ms), passed %d, takes %d%n", gate.serverLaneWaits, gate.serverLaneWaitNanos / 1e6,
            gate.serverLanePassed, gate.serverLaneTakes);
    }
}
