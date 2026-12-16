package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Item 21 (Create railway network): two independent regions concurrently mutating and iterating one shared unsynchronized HashMap
 * (as TrackGraph.connectNodes iterates nodes.values() while another region runs TrackPropagator.onRailAdded).
 * 1. Without a Gate.Lane, concurrent region units trigger ConcurrentModificationException (or map corruption).
 * 2. With a shared Gate.Lane taken inside each unit, both regions run to completion with zero errors, strict mutual exclusion, and
 * exact final map state.
 */
final class SharedMapLaneTest {
    private static final long HANG_NS = 10_000_000_000L;

    private SharedMapLaneTest() {}

    static void run() {
        reproduceWithoutLane();
        serializedWithLane();
    }

    private static void reproduceWithoutLane() {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        Land land = new Land(gate, new Clock(1000, 0), () -> {});
        land.add(Land.key(0, 0));
        land.add(Land.key(10, 0));
        List<Region> regions = land.regions();
        Region a = regions.get(0), b = regions.get(1);

        Map<Integer, Integer> shared = new HashMap<>();
        for (int i = 0; i < 64; i++) shared.put(i, i);
        AtomicBoolean failed = new AtomicBoolean();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Runnable workerA = () -> runWorker(gate, a, null, shared, 0, 4000, ready, go, failed, error, null, null);
        Runnable workerB = () -> runWorker(gate, b, null, shared, 100_000, 4000, ready, go, failed, error, null, null);

        Thread ta = new Thread(workerA, "shared-map-nolane-A");
        Thread tb = new Thread(workerB, "shared-map-nolane-B");
        ta.setDaemon(true);
        tb.setDaemon(true);
        ta.start();
        tb.start();
        await(ready);
        go.countDown();
        join(ta);
        join(tb);
        check(!ta.isAlive() && !tb.isAlive(), "shared map (no lane): both region threads ended");
        check(failed.get() && error.get() != null, "shared map (no lane): reproduced concurrent failure (" + error.get() + ")");
    }

    private static void serializedWithLane() {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        Land land = new Land(gate, new Clock(1000, 0), () -> {});
        land.add(Land.key(0, 0));
        land.add(Land.key(10, 0));
        List<Region> regions = land.regions();
        Region a = regions.get(0), b = regions.get(1);
        Gate.Lane lane = new Gate.Lane("create-railway");

        Map<Integer, Integer> shared = new HashMap<>();
        for (int i = 0; i < 64; i++) shared.put(i, i);
        int rounds = 500;
        AtomicBoolean failed = new AtomicBoolean();
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Runnable workerA = () -> runWorker(gate, a, lane, shared, 1_000, rounds, ready, go, failed, error, active, maxActive);
        Runnable workerB = () -> runWorker(gate, b, lane, shared, 100_000, rounds, ready, go, failed, error, active, maxActive);

        Thread ta = new Thread(workerA, "shared-map-lane-A");
        Thread tb = new Thread(workerB, "shared-map-lane-B");
        ta.setDaemon(true);
        tb.setDaemon(true);
        ta.start();
        tb.start();
        await(ready);
        go.countDown();
        join(ta);
        join(tb);
        check(!ta.isAlive() && !tb.isAlive(), "shared map (with lane): both region threads ended; " + gate.waits());
        check(!failed.get() && error.get() == null, "shared map (with lane): zero errors, got " + error.get());
        check(maxActive.get() == 1, "shared map (with lane): max concurrent users is 1, got " + maxActive.get());
        check(lane.holders.isEmpty(), "shared map (with lane): lane released after units");
        check(shared.size() == 64 + rounds * 2, "shared map (with lane): exact entry count " + shared.size() + " vs " + (64 + rounds * 2));
        System.out.printf("shared map lane: %d rounds x 2 regions, maxActive=%d, size=%d, waits=%d%n", rounds, maxActive.get(), shared.size(), gate.waits);
    }

    private static void runWorker(Gate gate, Region region, Gate.Lane lane, Map<Integer, Integer> shared, int baseKey, int rounds,
            CountDownLatch ready, CountDownLatch go, AtomicBoolean failed, AtomicReference<Throwable> error,
            AtomicInteger active, AtomicInteger maxActive) {
        Ctx ctx = new Ctx(Thread.currentThread().getName(), false);
        ready.countDown();
        await(go);
        for (int i = 0; i < rounds; i++) {
            if (lane == null && failed.get()) return;
            if (!gate.beginTick(ctx, region)) continue;
            gate.beginUnit(ctx);
            try {
                if (lane != null) gate.lane(ctx, lane);
                if (active != null) {
                    int now = active.incrementAndGet();
                    maxActive.accumulateAndGet(now, Math::max);
                }
                try {
                    // Mutate and iterate values(), matching TrackPropagator.onRailAdded -> TrackGraph.connectNodes.
                    shared.put(baseKey + i, i);
                    long sum = 0;
                    for (Integer v : shared.values()) sum += v;
                    if (sum < 0) throw new AssertionError("impossible");
                } finally {
                    if (active != null) active.decrementAndGet();
                }
            } catch (ConcurrentModificationException | NullPointerException | ArrayIndexOutOfBoundsException | ClassCastException e) {
                failed.set(true);
                error.compareAndSet(null, e);
                return;
            } catch (Throwable t) {
                failed.set(true);
                error.compareAndSet(null, t);
                return;
            } finally {
                gate.endUnit(ctx);
                gate.endTick(ctx);
            }
        }
    }

    private static void await(CountDownLatch latch) {
        long end = LoadClock.now() + HANG_NS, wallEnd = System.nanoTime() + LoadClock.WALL_CAP_NS;
        try {
            while (latch.getCount() > 0 && LoadClock.now() < end && System.nanoTime() < wallEnd) latch.await(100, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void join(Thread t) {
        try {
            t.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
