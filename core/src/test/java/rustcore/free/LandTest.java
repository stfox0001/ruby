package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Random merges, splits, FOLD and unfold while region threads tick and numbered tasks are sent from outside and from regions. Nothing
 * may be lost or doubled: every task runs once in the region owning its section, every scheduled tick fires once and after exactly its
 * delay in ticks of its section's owners, and every thing a task left in a section is there once at the end.
 */
final class LandTest {
    /** Few sections on a wide grid, so that regions keep meeting and parting. */
    private static final int GRID = 48, TARGET = 80, MAX_DELAY = 40;
    private static final int CAPACITY = 1 << 26;

    /** Bits for "ran" and "fired"; a second set bit is a double. */
    private static final class Once {
        final AtomicLongArray bits = new AtomicLongArray(CAPACITY / 64);
        final AtomicLong count = new AtomicLong(), doubles = new AtomicLong();

        void mark(long n) {
            int i = (int) (n >>> 6);
            long bit = 1L << (n & 63);
            while (true) {
                long old = bits.get(i);
                if ((old & bit) != 0) {
                    doubles.incrementAndGet();
                    return;
                }
                if (bits.compareAndSet(i, old, old | bit)) break;
            }
            count.incrementAndGet();
        }
    }

    private record Wait(long start, long delay) {}

    private LandTest() {}

    static void run(long seed, long wantedChanges) throws Exception {
        Sim sim = new Sim(seed, 1_000_000);
        Land land = sim.land;
        Random random = new Random(seed);
        Once ran = new Once(), fired = new Once();
        AtomicLong sent = new AtomicLong(), taskNumbers = new AtomicLong(), tickIds = new AtomicLong(), scheduled = new AtomicLong();
        AtomicLong misrouted = new AtomicLong(), wrongDelay = new AtomicLong(), crossSchedules = new AtomicLong(), thingsLeft = new AtomicLong();
        String[] firstWrong = new String[1];
        // While draining, region threads send and schedule nothing on their own; only the tasks still waiting run.
        java.util.concurrent.atomic.AtomicBoolean draining = new java.util.concurrent.atomic.AtomicBoolean();
        land.watch = (rs, start) -> {
            for (Region r : rs) sim.busy(r, start);
        };

        sim.start(14, (c, r, rnd) -> {
            sim.gate.beginUnit(c);
            sim.busy(r, true);
            try {
                sim.clock.tick(r.clock, rnd.nextDouble());
                for (Part p : r.parts.values()) p.ownTicks++;
                for (var e : r.parts.entrySet()) {
                    for (Part.Tick t : e.getValue().due(r.clock)) {
                        Wait w = (Wait) t.payload;
                        if (e.getValue().ownTicks - w.start() != w.delay()) {
                            wrongDelay.incrementAndGet();
                            if (firstWrong[0] == null) firstWrong[0] = "tick " + t.id + " fired after " + (e.getValue().ownTicks - w.start()) + " instead of " + w.delay();
                        }
                        fired.mark(t.id);
                    }
                }
                for (Region.Task t : r.takeTasks()) {
                    Part p = r.parts.get(t.section());
                    if (land.owner(t.section()) != r || p == null) {
                        misrouted.incrementAndGet();
                        continue;
                    }
                    ran.mark(t.number());
                    if (t.number() % 5 == 0) {
                        p.things.add(t.number());
                        thingsLeft.incrementAndGet();
                    }
                    if (t.number() % 3 == 0) {
                        // As the game: the caller computes the trigger from the time it sees; the owner's clock takes it.
                        long delay = 1 + rnd.nextInt(MAX_DELAY);
                        long visible = r.clock.shown();
                        p.schedule(tickIds.getAndIncrement(), Clock.schedule(visible, visible + delay, r.clock), r.clock, new Wait(p.ownTicks, delay));
                        scheduled.incrementAndGet();
                    }
                }
                if (!draining.get() && rnd.nextInt(4) == 0) {
                    long s = Land.key(rnd.nextInt(GRID), rnd.nextInt(GRID));
                    land.send(new Region.Task(taskNumbers.getAndIncrement(), s, null));
                    sent.incrementAndGet();
                }
                if (!draining.get() && rnd.nextInt(6) == 0) {
                    // Enter another region and schedule there, with this region's visible time.
                    long s = Land.key(rnd.nextInt(GRID), rnd.nextInt(GRID));
                    for (int tries = 0; tries < 5; tries++) {
                        Region t = land.owner(s);
                        if (t == land.VOID || t == r) break;
                        sim.gate.enter(c, t);
                        if (t.retired() || land.owner(s) != t) {
                            sim.gate.leave(c, t);
                            continue;
                        }
                        sim.busy(t, true);
                        Part p = t.parts.get(s);
                        long delay = 1 + rnd.nextInt(MAX_DELAY);
                        long visible = r.clock.shown();
                        p.schedule(tickIds.getAndIncrement(), Clock.schedule(visible, visible + delay, t.clock), t.clock, new Wait(p.ownTicks, delay));
                        scheduled.incrementAndGet();
                        crossSchedules.incrementAndGet();
                        sim.busy(t, false);
                        break;
                    }
                }
            } finally {
                sim.busy(r, false);
                sim.gate.endUnit(c);
                sim.units.incrementAndGet();
            }
        });

        // Two outside threads send numbered tasks to random sections, with or without land.
        Thread[] producers = new Thread[2];
        java.util.concurrent.atomic.AtomicBoolean stopProducers = new java.util.concurrent.atomic.AtomicBoolean();
        for (int i = 0; i < producers.length; i++) {
            Random pr = new Random(seed * 7 + i);
            producers[i] = new Thread(() -> {
                while (!stopProducers.get()) {
                    land.send(new Region.Task(taskNumbers.getAndIncrement(), Land.key(pr.nextInt(GRID), pr.nextInt(GRID)), null));
                    sent.incrementAndGet();
                    java.util.concurrent.locks.LockSupport.parkNanos(20_000);
                }
            }, "producer-" + i);
            producers[i].setDaemon(true);
            producers[i].start();
        }

        long started = System.nanoTime(), nextWindow = 0, ops = 0, audits = 0, lastPrint = started;
        String broken = null;
        List<Long> filled = new java.util.ArrayList<>();
        while (land.merges + land.splits < wantedChanges && broken == null && !sim.stopping) {
            sim.steps.poll(sim.gate);
            long now = System.nanoTime();
            if (now >= nextWindow) {
                sim.window();
                nextWindow = now + 1_000_000;
            }
            ops++;
            if (ops % 4000 == 0) land.fold();
            else if (ops % 4000 == 400) land.unfold();
            if (filled.size() < TARGET) {
                long s = Land.key(random.nextInt(GRID), random.nextInt(GRID));
                if (!land.hasLand(s)) {
                    land.add(s);
                    filled.add(s);
                }
            } else {
                int i = random.nextInt(filled.size());
                long s = filled.get(i);
                filled.set(i, filled.get(filled.size() - 1));
                filled.remove(filled.size() - 1);
                land.remove(s);
            }
            sim.setRegions(land.regions());
            if (ops % 10 == 0) {
                broken = land.audit();
                audits++;
            }
            sim.watchdog();
            // Some time between land changes, so that region threads tick, send and enter in between.
            for (long until = System.nanoTime() + 30_000; System.nanoTime() < until; ) Thread.onSpinWait();
            if (now - lastPrint > 10_000_000_000L) {
                lastPrint = now;
                System.out.printf("  ... %d s: merges=%d splits=%d ops=%d regions=%d sent=%d ran=%d%n", (now - started) / 1_000_000_000L, land.merges, land.splits, ops,
                    land.regions().size(), sent.get(), ran.count.get());
            }
        }
        long changesSeconds = (System.nanoTime() - started) / 1_000_000_000L;
        stopProducers.set(true);
        draining.set(true);
        for (Thread p : producers) p.join();
        // Land everywhere and no fold, so every waiting task and saved tick comes back.
        land.unfold();
        for (int x = 0; x < GRID; x++) {
            for (int z = 0; z < GRID; z++) {
                if (!land.hasLand(Land.key(x, z))) land.add(Land.key(x, z));
            }
        }
        sim.setRegions(land.regions());
        String finalAudit = land.audit();
        // In LoadClock time (a busy machine must not end the drain early or late), at most WALL_CAP_NS of wall time.
        long drainEnd = LoadClock.now() + 120_000_000_000L, drainWallEnd = System.nanoTime() + LoadClock.WALL_CAP_NS;
        // Done when everything sent ran and everything scheduled fired, and nothing changed for 200 ms (a tick may be between running a
        // task and scheduling its tick).
        long[] lastSeen = new long[4];
        long stableSince = LoadClock.now();
        while (LoadClock.now() < drainEnd && System.nanoTime() < drainWallEnd) {
            long[] now4 = {sent.get(), ran.count.get() + misrouted.get(), scheduled.get(), fired.count.get()};
            if (!java.util.Arrays.equals(now4, lastSeen)) {
                lastSeen = now4;
                stableSince = LoadClock.now();
            } else if (now4[1] >= now4[0] && now4[3] >= now4[2] && LoadClock.now() - stableSince > 200_000_000L) {
                break;
            }
            sim.steps.poll(sim.gate);
            sim.window();
            sim.watchdog();
            java.util.concurrent.locks.LockSupport.parkNanos(200_000);
        }
        sim.stop();
        long inRegions = 0;
        for (Region r : land.regions()) inRegions += r.waitingTasks();
        long things = 0;
        java.util.Set<Object> distinct = new java.util.HashSet<>();
        long leftTicks = 0;
        for (Region r : land.regions()) {
            for (Part p : r.parts.values()) {
                things += p.things.size();
                distinct.addAll(p.things);
                leftTicks += p.scheduled();
            }
        }
        System.out.printf("land seed=%d: merges=%d splits=%d folds=%d unfolds=%d regionsMade=%d regionsEnded=%d landOps=%d audits=%d in %d s; regions at end=%d%n",
            seed, land.merges, land.splits, land.folds, land.unfolds, land.created, land.ended, ops, audits, changesSeconds, land.regions().size());
        System.out.printf("  tasks sent=%d ran=%d doubles=%d misrouted=%d leftInVoid=%d leftInRegions=%d; scheduled ticks=%d (into entered regions %d) fired=%d doubles=%d wrongDelay=%d left=%d savedLeft=%d; things=%d distinct=%d expected=%d%n",
            sent.get(), ran.count.get(), ran.doubles.get(), misrouted.get(), land.VOID.waitingTasks(), inRegions, scheduled.get(), crossSchedules.get(), fired.count.get(), fired.doubles.get(),
            wrongDelay.get(), leftTicks, land.savedTicks(), things, distinct.size(), thingsLeft.get());
        System.out.println("  " + sim.counters());
        if (broken != null) System.out.println("  audit: " + broken);
        if (firstWrong[0] != null) System.out.println("  first wrong delay: " + firstWrong[0]);
        if (sim.firstOverlap != null) System.out.println("  first overlap: " + sim.firstOverlap);
        check(broken == null && finalAudit == null, "land rules hold: " + broken + " / " + finalAudit);
        check(land.merges + land.splits >= wantedChanges, "land: " + wantedChanges + " merges and splits");
        check(ran.count.get() == sent.get() && ran.doubles.get() == 0 && misrouted.get() == 0, "land: every task ran exactly once in its owner");
        check(fired.count.get() == scheduled.get() && fired.doubles.get() == 0 && wrongDelay.get() == 0, "land: every scheduled tick fired once after its delay");
        check(things == thingsLeft.get() && distinct.size() == things, "land: no thing lost or doubled");
        check(sim.overlaps.get() == 0, "land: the Server thread never moved a region while it ticked");
    }
}
