package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Offline tests of the free regions model, without a server. Run:
 * java -cp classes/java/main;classes/java/test rustcore.free.ModelTest [ruby] [clock] [fold] [toggle] [order] [lend] [stall] [patience] [frozen] [late] [mail] [gate seconds seeds] [stage2 ops seeds] [land merges seeds] [pin steps seeds] [leaf]
 * Exit code 0 only if every test passed.
 */
public final class ModelTest {
    static final List<String> FAILED = java.util.Collections.synchronizedList(new ArrayList<>());

    static void check(boolean ok, String what) {
        if (!ok) {
            FAILED.add(what);
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] args) throws Exception {
        String only = args.length > 0 ? args[0] : "all";
        long started = System.nanoTime();
        if (only.equals("all") || only.equals("ruby")) RubyTest.run();
        if (only.equals("all") || only.equals("detect")) DetectTest.run();
        if (only.equals("all") || only.equals("scan")) ScanPolicyTest.run();
        if (only.equals("all") || only.equals("round")) TickRoundTest.run();
        if (only.equals("all") || only.equals("clock")) ClockTest.run();
        if (only.equals("all") || only.equals("fold")) FoldTest.run();
        if (only.equals("all") || only.equals("toggle")) ToggleTest.run();
        if (only.equals("all") || only.equals("order")) OrderTest.run();
        if (only.equals("all") || only.equals("lend")) LendTest.run();
        if (only.equals("all") || only.equals("lane")) {
            SavedDataLaneTest.run();
            SharedMapLaneTest.run();
        }
        if (only.equals("all") || only.equals("stall")) StallTest.run();
        if (only.equals("all") || only.equals("patience")) PatienceTest.run();
        if (only.equals("all") || only.equals("frozen")) FrozenTest.run();
        if (only.equals("all") || only.equals("late")) LateStartTest.run();
        if (only.equals("all") || only.equals("mail")) TickMailTest.run();
        if (only.equals("all") || only.equals("gate")) {
            GateTest.nested();
            GateTest.scopedStop();
            GateTest.stopWaitReport();
            GateTest.yields();
            GateTest.windowStop();
            GateTest.failingStop();
            int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 20;
            int seeds = args.length > 2 ? Integer.parseInt(args[2]) : 3;
            for (int s = 1; s <= seeds; s++) {
                for (GateTest.Mix mix : GateTest.Mix.values()) GateTest.run(s, 20, 14, seconds, mix);
            }
        }
        if (only.equals("all") || only.equals("stage2")) {
            // The window STOP, the land changes kept back for stopped regions, and the STOP budget.
            GateTest.windowStop();
            GateTest.failingStop();
            GateTest.fallbackPark();
            StopBudgetTest.run();
            StopRuleTest.run();
            int ops = args.length > 1 ? Integer.parseInt(args[1]) : 5_000;
            int seeds = args.length > 2 ? Integer.parseInt(args[2]) : 5;
            for (int s = 1; s <= seeds; s++) LandQueueTest.run(s, ops);
        }
        if (only.equals("all") || only.equals("land")) {
            long merges = args.length > 1 ? Long.parseLong(args[1]) : 100_000;
            int seeds = args.length > 2 ? Integer.parseInt(args[2]) : 1;
            for (int s = 1; s <= seeds; s++) LandTest.run(s, merges);
        }
        if (only.equals("all") || only.equals("leaf")) {
            for (int s = 1; s <= 5; s++) LeafDepthTest.run(s, 200_000);
            LeafDepthTest.exclusive(1, 6, 20_000);
        }
        if (only.equals("all") || only.equals("pin")) {
            int steps = args.length > 1 ? Integer.parseInt(args[1]) : 10_000;
            int seeds = args.length > 2 ? Integer.parseInt(args[2]) : 5;
            for (int s = 1; s <= seeds; s++) PinTest.run(s, steps);
        }
        System.out.printf("%s after %.0f s: %s%n", FAILED.isEmpty() ? "ALL PASSED" : "FAILED", (System.nanoTime() - started) / 1e9, FAILED);
        System.exit(FAILED.isEmpty() ? 0 : 1);
    }

    /** Spins a little, so that two threads in the same region at once are likely to overlap. */
    static void work(Random random) {
        int n = 20 + random.nextInt(60);
        for (int i = 0; i < n; i++) Thread.onSpinWait();
    }
}
