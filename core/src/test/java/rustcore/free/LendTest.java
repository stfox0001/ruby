package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * R7: a circle of waits through Gate.lend. Region B, inside a unit, holds VOID (it changed a chunk without land) and then asks for the
 * STOP; region C waits in lend for a chunk of a VOID section, whose step the Server thread can run only in VOID. The circle
 * B -> C -> step -> B must be found and broken. Before, a lend request had no edges and all three waited for ever.
 */
final class LendTest {
    private static final long HANG_NS = 10_000_000_000L;
    /** Stand-ins for two levels (R7L: steps and lends carry their level). */
    private static final Object OVERWORLD = new Object(), NETHER = new Object();
    private static final long CHUNK = 42L;

    private LendTest() {}

    /** Waits up to HANG_NS of LoadClock time (at most WALL_CAP_NS of wall time); the checks after it tell when it ran out. */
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
        check(regions.size() == 2, "lend: two regions");
        Region b = regions.get(0), c = regions.get(1);
        long voidSection = Land.key(1000, 0);
        check(land.owner(voidSection) == land.VOID, "lend: the chunk's section has no land");

        CountDownLatch bInVoid = new CountDownLatch(1), cLending = new CountDownLatch(1), stepRefused = new CountDownLatch(1);
        AtomicBoolean stepRan = new AtomicBoolean(), bStopped = new AtomicBoolean(), cLoaded = new AtomicBoolean();
        Gate.Step step = new Gate.Step(voidSection, OVERWORLD, CHUNK, () -> land.owner(voidSection), null, () -> stepRan.set(true));

        Thread tb = new Thread(() -> {
            Ctx cb = new Ctx("B", false);
            if (!gate.beginTick(cb, b)) return;
            gate.beginUnit(cb);
            try {
                gate.enter(cb, land.VOID);
                bInVoid.countDown();
                await(stepRefused);
                gate.stopAll(cb);
                bStopped.set(gate.mayTouch(cb, c));
            } finally {
                gate.endUnit(cb);
                gate.endTick(cb);
            }
        }, "lend-B");
        Thread tc = new Thread(() -> {
            Ctx cc = new Ctx("C", false);
            if (!gate.beginTick(cc, c)) return;
            gate.beginUnit(cc);
            try {
                await(bInVoid);
                gate.lend(cc, voidSection, OVERWORLD, CHUNK, () -> {
                    cLending.countDown();
                    // Like the join on the chunk future: it ends when the Server thread ran the step (or, without the fix, at the deadline).
                    long end = LoadClock.now() + HANG_NS;
                    while (!stepRan.get() && LoadClock.now() < end) LockSupport.parkNanos(100_000);
                    return null;
                });
                cLoaded.set(stepRan.get());
            } finally {
                gate.endUnit(cc);
                gate.endTick(cc);
            }
        }, "lend-C");
        tb.setDaemon(true);
        tc.setDaemon(true);
        tb.start();
        tc.start();

        await(cLending);
        check(!steps.runOrQueue(step, null), "lend: the step is refused while B runs in VOID");
        stepRefused.countDown();
        long end = LoadClock.now() + HANG_NS + 5_000_000_000L, wallEnd = System.nanoTime() + LoadClock.WALL_CAP_NS;
        while ((tb.isAlive() || tc.isAlive()) && LoadClock.now() < end && System.nanoTime() < wallEnd) {
            steps.poll(gate);
            LockSupport.parkNanos(100_000);
        }
        check(!tb.isAlive() && !tc.isAlive(), "lend: B and C end; " + gate.waits());
        check(cLoaded.get(), "lend: the step ran while C waited in lend (circle B -> C -> step -> B broken)");
        check(bStopped.get(), "lend: B got the STOP afterwards");
        check(gate.nested > 0, "lend: counted as a circle break");
        System.out.printf("lend: step ran %s, C loaded %s, B stopped %s, nested %d, last circle: %s%n", stepRan.get(), cLoaded.get(), bStopped.get(), gate.nested,
            gate.lastCircle);
        falseCircle();
    }

    /**
     * R7L: no false circle. Region L lends for a chunk of one level; a queued step of another level with the same section key wants region
     * R, whose thread B (not lending) waits to enter L. L's load needs no step, so there is no circle: L's call ends, B enters L after L's
     * unit, and the step runs after B's unit. Before, a lend's edges were every queued step of the key, and the step passed B mid-unit.
     */
    private static void falseCircle() {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        Land land = new Land(gate, new Clock(1000, 0), () -> {});
        land.add(Land.key(0, 0));
        land.add(Land.key(10, 0));
        List<Region> regions = land.regions();
        check(regions.size() == 2, "lend false circle: two regions");
        Region r = regions.get(0), l = regions.get(1);
        long section = Land.key(1000, 0);

        CountDownLatch bInUnit = new CountDownLatch(1), lLending = new CountDownLatch(1), stepQueued = new CountDownLatch(1), loaded = new CountDownLatch(1);
        AtomicBoolean stepRan = new AtomicBoolean(), stepDuringB = new AtomicBoolean(), bEntered = new AtomicBoolean();
        Gate.Step step = new Gate.Step(section, OVERWORLD, CHUNK, () -> r, null, () -> stepRan.set(true));

        Thread tb = new Thread(() -> {
            Ctx cb = new Ctx("B", false);
            if (!gate.beginTick(cb, r)) return;
            gate.beginUnit(cb);
            try {
                bInUnit.countDown();
                await(stepQueued);
                gate.enter(cb, l);
                bEntered.set(true);
            } finally {
                stepDuringB.set(stepRan.get());
                gate.endUnit(cb);
                gate.endTick(cb);
            }
        }, "false-B");
        Thread tl = new Thread(() -> {
            Ctx cl = new Ctx("L", false);
            if (!gate.beginTick(cl, l)) return;
            gate.beginUnit(cl);
            try {
                gate.lend(cl, section, NETHER, CHUNK, () -> {
                    lLending.countDown();
                    // The chunk loads without any Gate step (worldgen, or a status below FULL).
                    await(loaded);
                    return null;
                });
            } finally {
                gate.endUnit(cl);
                gate.endTick(cl);
            }
        }, "false-L");
        tb.setDaemon(true);
        tl.setDaemon(true);
        tb.start();
        tl.start();

        await(bInUnit);
        await(lLending);
        check(!steps.runOrQueue(step, null), "lend false circle: the step is refused while B runs in R");
        stepQueued.countDown();
        long end = LoadClock.now() + HANG_NS;
        while (!gate.waits().contains("B waits for ENTER") && LoadClock.now() < end) LockSupport.parkNanos(100_000);
        check(gate.waits().contains("B waits for ENTER"), "lend false circle: B waits to enter L; " + gate.waits());
        // Many circle searches (every waiter searches each PARK_NS); a false edge would let the step pass B here.
        end = LoadClock.now() + 500_000_000L;
        while (LoadClock.now() < end) {
            steps.poll(gate);
            LockSupport.parkNanos(100_000);
        }
        check(!stepRan.get(), "lend false circle: the other level's step did not pass B while L lends; " + gate.lastCircle);
        check(gate.nested == 0, "lend false circle: no circle break; " + gate.lastCircle);
        loaded.countDown();
        end = LoadClock.now() + HANG_NS + 5_000_000_000L;
        long wallEnd = System.nanoTime() + LoadClock.WALL_CAP_NS;
        while ((tb.isAlive() || tl.isAlive() || !stepRan.get()) && LoadClock.now() < end && System.nanoTime() < wallEnd) {
            steps.poll(gate);
            LockSupport.parkNanos(100_000);
        }
        check(!tb.isAlive() && !tl.isAlive(), "lend false circle: B and L end; " + gate.waits());
        check(bEntered.get(), "lend false circle: B entered L after L's unit");
        check(!stepDuringB.get(), "lend false circle: the step did not run inside B's unit");
        check(stepRan.get(), "lend false circle: the step ran after B's unit");
        System.out.printf("lend false circle: step ran %s, during B %s, B entered %s, nested %d%n", stepRan.get(), stepDuringB.get(), bEntered.get(), gate.nested);
    }
}
