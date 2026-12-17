package rustcore.free;

/**
 * The STOP budget. A STOP that stopped nobody costs nothing; with a cost c per STOP and a share p, STOPs are at least c / p apart;
 * 0 means never, 100% or more means no limit; the cost follows the newer STOPs.
 */
final class StopBudgetTest {
    private StopBudgetTest() {}

    static void run() {
        long ms = 1_000_000L;
        StopBudget b = new StopBudget(0.15);
        boolean first = b.allows(0);
        b.stopped(0, 3 * ms, 0);
        boolean free = b.allows(1) && b.gap() == 0;
        b.stopped(100 * ms, 103 * ms, 2); // 3 ms: the next STOP 20 ms later at the earliest
        boolean gap = b.gap() == 20 * ms && !b.allows(110 * ms) && b.allows(120 * ms);
        for (int i = 0; i < 50; i++) b.stopped(200 * ms + i * 100 * ms, 200 * ms + i * 100 * ms + ms, 1);
        boolean follows = Math.abs(b.cost() - ms) < ms / 100;
        b.stopped(6000 * ms, 6030 * ms, 1);
        ModelTest.check(b.cost() < 10 * ms && !b.allows(6199 * ms) && b.allows(6200 * ms),
                "stop budget: a sudden 30 ms STOP costs 200 ms even with a low mean");
        b.stopped(6200 * ms, 6201 * ms, 1);
        ModelTest.check(b.gap() > 7 * ms, "stop budget: keep the mean floor after a cheap STOP");
        boolean never = !new StopBudget(0).allows(0);
        StopBudget all = new StopBudget(1.0);
        all.stopped(0, 50 * ms, 3);
        boolean unlimited = all.allows(1);
        System.out.printf("stop budget: first=%b free=%b gap=%b follows=%b never=%b unlimited=%b%n", first, free, gap, follows, never, unlimited);
        if (!(first && free && gap && follows && never && unlimited)) throw new AssertionError("stop budget");
    }
}
