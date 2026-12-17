package rustcore.free;

import static rustcore.free.ModelTest.check;

final class TickRoundTest {
    static void run() throws InterruptedException {
        ticketDuringTransfer();
        transfers();
        freezeStep();
        ChunkOrderTest.run();
        System.out.println("TickRound verified cross-level handoff, chunk tickets, freeze, and step");
    }

    /** The server must pump chunk work before parking, even under a portal's STOP. */
    private static void ticketDuringTransfer() throws InterruptedException {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        TickRound round = new TickRound();
        round.begin();
        Land land = new Land(gate, new Clock(0, 0), () -> {});
        long section = Land.key(0, 0);
        land.add(section);
        Region source = land.owner(section);
        var ticket = new java.util.concurrent.CompletableFuture<Boolean>();
        var requested = new java.util.concurrent.atomic.AtomicBoolean();
        boolean[] delivered = {false};
        check(!gate.hasChunkWaiter(), "should not process chunks early when idle");
        Thread worker = new Thread(() -> {
            Ctx ctx = new Ctx("portal", false);
            if (!gate.beginTick(ctx, source)) return;
            gate.beginUnit(ctx);
            try {
                gate.stopAll(ctx);
                boolean loaded = gate.lend(ctx, section, () -> {
                    requested.set(true);
                    return ticket.join();
                });
                round.handOff(() -> delivered[0] = loaded && gate.holdsAll());
            } finally {
                gate.endUnit(ctx);
                gate.endTick(ctx);
            }
        });
        worker.setDaemon(true);
        worker.start();
        long deadline = System.nanoTime() + 10_000_000_000L;
        round.awaitLevel(gate, () -> !worker.isAlive(), () -> {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for level handoff");
            if (requested.get() && gate.hasChunkWaiter()) ticket.complete(true);
            java.util.concurrent.locks.LockSupport.parkNanos(50_000);
        });
        worker.join();
        check(!gate.hasChunkWaiter(), "should not keep polling chunks after handoff");
        round.finishLevel();
        check(delivered[0], "portal chunk ticket and handoff should finish before leaving level");
        gate.releaseWindow();
    }

    private static void transfers() {
        TickRound round = new TickRound();
        round.begin();
        int[] owner = {0};
        int[] lastWalk = {-1};
        int[] visits = {0, 0, 0};
        boolean[] ticket = {false};
        for (int level = 0; level < 3; level++) {
            int walk = round.nextLevel();
            if (level == 1) check(ticket[0], "should receive chunk ticket before Nether starts ticking");
            // A player keeps its identity. Two region lists see it, but only one may tick it.
            for (int region = 0; region < 2; region++) {
                if (owner[0] != level || lastWalk[0] == walk) continue;
                lastWalk[0] = walk;
                visits[level]++;
                if (level == 0) {
                    round.handOff(() -> ticket[0] = true);
                    round.handOff(() -> owner[0] = 1);
                } else round.handOff(() -> owner[0] = 0);
            }
            round.finishLevel();
        }
        check(visits[0] == 1 && visits[1] == 1 && visits[2] == 0, "transfer to later level should tick in same tick; return to earlier level must not re-run");
        check(owner[0] == 0, "handoff back to original level should finish in same tick");
    }

    private static void freezeStep() {
        TickRound round = new TickRound();
        int[] reads = {0};
        Clock clock = new Clock(0, 0);
        Clock.Own[] regions = {clock.fresh(), clock.fresh(), clock.fresh(), clock.fresh()};
        boolean[] run = {true, false, false, true, false, true, true, false};
        int expected = 0;
        for (int tick = 0; tick < run.length; tick++) {
            round.begin();
            boolean step = run[tick];
            if (step) expected++;
            clock.sync(expected, tick + 1);
            for (int i = 0; i < regions.length; i++) {
                if (i % 2 == 0) round.nextLevel();
                boolean value = i == 0 ? step : !step;
                if (round.running(() -> { reads[0]++; return value; })) clock.tick(regions[i], 0);
                else clock.hold(regions[i]);
                check(regions[i].tickTime() == expected, "freeze/step mismatch at tick " + tick + ", region " + i);
            }
            check(reads[0] == tick + 1, "should read Carpet state only once per tick");
        }
    }
}
