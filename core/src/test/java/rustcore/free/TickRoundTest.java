package rustcore.free;

import static rustcore.free.ModelTest.check;

final class TickRoundTest {
    static void run() throws InterruptedException {
        ticketDuringTransfer();
        transfers();
        freezeStep();
        ChunkOrderTest.run();
        System.out.println("TickRound 已檢查跨維度交接、區塊票、凍結與步進");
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
        check(!gate.hasChunkWaiter(), "空閒時不應提前處理區塊");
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
            if (System.nanoTime() > deadline) throw new AssertionError("等待維度交接逾時");
            if (requested.get() && gate.hasChunkWaiter()) ticket.complete(true);
            java.util.concurrent.locks.LockSupport.parkNanos(50_000);
        });
        worker.join();
        check(!gate.hasChunkWaiter(), "交接完成後不應繼續輪詢區塊");
        round.finishLevel();
        check(delivered[0], "傳送門區塊票與交接應在離開維度前完成");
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
            if (level == 1) check(ticket[0], "地獄開始更新前應收到區塊票");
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
        check(visits[0] == 1 && visits[1] == 1 && visits[2] == 0, "往後續維度應在同 tick 更新，回到先前維度不得重跑");
        check(owner[0] == 0, "返回原維度的交接應在同 tick 完成");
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
                check(regions[i].tickTime() == expected, "凍結與步進的 tick " + tick + "，分區 " + i);
            }
            check(reads[0] == tick + 1, "每個 tick 只讀一次 Carpet 狀態");
        }
    }
}
