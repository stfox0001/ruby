package rustcore.free;

/**
 * When the window's STOP helps (StopRule). Unit checks of the rule, then a small deterministic model of one region and
 * the global window (RULE measures the legacy trigger alone, ADAPTIVE includes the cost and recovery gates): a region whose tick fits between two windows must cost the window no more wait with the rule than with the old park
 * (the STOP-always mode loses the phase and waits more), and a region whose tick does not fit must still get the STOP.
 */
final class StopRuleTest {
    private StopRuleTest() {}

    static final long MS = 1_000_000L;
    static final long PERIOD = 50 * MS;

    static void run() {
        boolean first = StopRule.mean(0, 20 * MS) == 20 * MS;
        boolean follows = true;
        long m = 0;
        for (int i = 0; i < 100; i++) m = StopRule.mean(m, 70 * MS);
        follows = Math.abs(m - 70 * MS) < MS / 10;
        boolean light = !StopRule.helps(20 * MS, 0, 30 * MS, PERIOD);
        boolean heavy = StopRule.helps(65 * MS, 0, 5 * MS, PERIOD);
        boolean overrun = StopRule.helps(20 * MS, 0, 101 * MS, PERIOD) && !StopRule.helps(45 * MS, 0, 60 * MS, PERIOD);
        boolean exact = !StopRule.helps(PERIOD, 0, PERIOD, PERIOD);
        boolean idle = !StopRule.anyHelps(new long[] {90 * MS, 10 * MS}, new long[] {0, 1}, 2, 10 * MS, PERIOD);
        boolean any = StopRule.anyHelps(new long[] {10 * MS, 90 * MS}, new long[] {1, 1}, 2, 10 * MS, PERIOD);
        System.out.printf("stop rule: first=%b follows=%b light=%b heavy=%b overrun=%b exact=%b idle=%b any=%b%n", first, follows, light, heavy, overrun, exact, idle, any);
        ModelTest.check(first && follows && light && heavy && overrun && exact && idle && any, "stop rule: unit checks");

        StopRule policy = new StopRule();
        ModelTest.check(!policy.cheap(PERIOD), "cold start must park");
        for (int i = 0; i < 600; ++i) {
            policy.record((10 + i % 3) * MS, false);
            ModelTest.check(!policy.cheap(PERIOD), "FEC window must park");
        }
        policy.record(3 * MS, false);
        ModelTest.check(!policy.cheap(PERIOD), "one cheap window cannot override the mean");
        for (int i = 0; i < 20; i++) policy.record(3 * MS, false);
        ModelTest.check(policy.cheap(PERIOD) && !StopRule.multipleHeavy(java.util.List.of(50L, 70L), x -> x * MS, PERIOD)
                && StopRule.multipleHeavy(java.util.List.of(20L, 69L, 70L, 52L), x -> x * MS, PERIOD), "heavy peers");
        ModelTest.check(!policy.straggler(70 * MS, 0, 49 * MS, PERIOD)
                && policy.straggler(70 * MS, 0, 50 * MS, PERIOD)
                && !policy.straggler(70 * MS, 0, 68 * MS, PERIOD)
                && policy.straggler(20 * MS, 0, 101 * MS, PERIOD), "isolate overruns and avoid near finishes");
        policy.record(3 * MS, true);
        ModelTest.check(!policy.cheap(PERIOD), "must finish interrupted ticks");
        policy.record(3 * MS, false);
        ModelTest.check(policy.cheap(PERIOD), "recover after park");
        policy.record(6 * MS, false);
        ModelTest.check(!policy.cheap(PERIOD), "latest cost overrides cheap mean");

        // The model: grace 5 ms, STOP latency 0.5 ms (one item), window 3 ms. Ticks jitter by up to +-20% (fixed seed).
        // The region's tick grid against the Server thread's: offset 0 begins each tick at the ask, the others put tick ends across it.
        for (long offset : new long[] {0, 20 * MS, 40 * MS}) {
            for (long tick : new long[] {10 * MS, 20 * MS, 35 * MS, 45 * MS}) {
                double park = sim(tick, Mode.PARK, 1, offset), stop = sim(tick, Mode.STOP, 1, offset), rule = sim(tick, Mode.RULE, 1, offset);
                System.out.printf("stop rule model, tick %d ms, offset %d ms: wait per window park %.2f ms, STOP always %.2f ms, rule %.2f ms%n", tick / MS, offset / MS, park, stop, rule);
                ModelTest.check(sim(tick, Mode.ADAPTIVE, 1, offset) <= park + 0.01, "adaptive: light load");
                ModelTest.check(rule <= park + 0.01, "stop rule: a " + tick / MS + " ms region (offset " + offset / MS + " ms) waits longer with the rule than with the park");
            }
            for (long tick : new long[] {60 * MS, 70 * MS, 120 * MS}) {
                double park = sim(tick, Mode.PARK, 2, offset), rule = sim(tick, Mode.RULE, 2, offset), stop = sim(tick, Mode.STOP, 2, offset);
                System.out.printf("stop rule model, tick %d ms, offset %d ms: wait per window park %.2f ms, STOP always %.2f ms, rule %.2f ms%n", tick / MS, offset / MS, park, stop, rule);
                double adaptive = sim(tick, Mode.ADAPTIVE, 2, offset);
                System.out.printf("adaptive wait %.2f ms vs park %.2f ms%n", adaptive, park);
                if (tick == 120 * MS) ModelTest.check(adaptive < park, "adaptive: isolated 120 ms region");
                ModelTest.check(Math.abs(rule - stop) < 0.1, "stop rule: a " + tick / MS + " ms region does not get the STOP");
                ModelTest.check(rule < park, "stop rule: the STOP does not help a " + tick / MS + " ms region");
            }
        }
    }

    enum Mode { PARK, STOP, RULE, ADAPTIVE }

    /**
     * One region and the Server thread's global tick, 2000 windows; returns the mean window wait in ms. The Server thread asks for a window
     * every period (at once when it is late); the window waits for the region's tick end (PARK), or after the grace stops it at its next
     * item (STOP), or does that only when StopRule says so (RULE, re-asked as the wait goes on). The region's ticks are due every period
     * (Scheduler: ideal + period) and begin when due and not held by the window.
     */
    static double sim(long tick, Mode mode, long seed, long offset) {
        final long grace = 5 * MS, latency = MS / 2, window = 3 * MS;
        StopRule policy = new StopRule();
        java.util.Random rnd = new java.util.Random(seed);
        long ideal = offset;     // when the region's next tick is due
        long began = -1;         // its current tick's start, -1 when not in a tick
        long left = 0;           // own time still to run in the current tick
        long mean = 0;
        long held = 0;           // how long windows held the current tick (a gate wait: not own time)
        long now = 0, ask = 0, waited = 0;
        int windows = 2000;
        for (int k = 0; k < windows; k++) {
            // The region runs until the ask.
            while (true) {
                if (began < 0) {
                    long start = Math.max(ideal, now);
                    if (start >= ask) break;
                    began = start;
                    left = tick + (long) ((rnd.nextDouble() - 0.5) * 0.4 * tick);
                    now = start;
                }
                long end = now + left;
                if (end > ask) {
                    left -= ask - now;
                    now = ask;
                    break;
                }
                now = end;
                mean = StopRule.mean(mean, now - began - held);
                held = 0;
                began = -1;
                ideal = ideal + PERIOD;
                if (now - ideal > 2000 * MS) ideal = now;
            }
            now = ask;
            // The window: wait for the tick end, or STOP.
            long wait;
            if (began < 0) {
                wait = 0;
            } else {
                long t = now;
                boolean stopped = false;
                long deadline = now + left;
                while (t < deadline) {
                    if (t - now >= grace && (mode == Mode.STOP || mode == Mode.RULE && StopRule.helps(mean, began, t, PERIOD)
                            || mode == Mode.ADAPTIVE && policy.cheap(PERIOD) && policy.straggler(mean, began, t, PERIOD))) {
                        stopped = true;
                        break;
                    }
                    t = Math.min(deadline, t + MS / 10); // the wait loop turns every 0.1 ms
                }
                if (stopped) {
                    wait = t - now + latency;
                    left -= wait;
                    if (left <= 0) {
                        // It reached its end meanwhile: parked.
                        wait += left;
                        left = 0;
                    }
                } else {
                    wait = left;
                    left = 0;
                }
                if (left == 0) {
                    mean = StopRule.mean(mean, now + wait - began - held);
                    held = 0;
                    began = -1;
                    ideal = ideal + PERIOD;
                    if (now + wait - ideal > 2000 * MS) ideal = now + wait;
                }
            }
            policy.record(window, began >= 0);
            waited += wait;
            if (began >= 0) held += window;
            now += wait + window;
            // The stopped region resumes after the release; its tick start stays (the spike test uses wall time), its own time leaves the hold out.
            ask = Math.max(ask + PERIOD, now);
        }
        return waited / (double) windows / MS;
    }
}
