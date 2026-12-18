package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.Random;

/** Tests shared game time, private scheduled-tick clocks, and tick counts. */
final class ClockTest {
    private ClockTest() {}

    static void run() {
        Random random = new Random(7);
        for (int every : new int[] {1, 2, 3, 4, 7, 20, 0, -1}) shown(random, every);
        count(random);
        delays(random);
        join(random);
        hold(random);
        System.out.println("clock done");
    }

    /** Verifies frozen ticks keep tickTime, never lower shown time, and increment count. */
    private static void hold(Random random) {
        for (int i = 0; i < 2_000; i++) {
            long game = 10_000L + random.nextInt(1000);
            Clock clock = new Clock(game, (int) game);
            Clock.Own a = clock.fresh();
            for (int k = random.nextInt(20); k > 0; k--) {
                clock.window(a.shown());
                clock.tick(a, random.nextDouble());
            }
            long tick = a.tickTime(), shown = a.shown();
            int count = a.count();
            int frozen = 1 + random.nextInt(50);
            long setTo = random.nextBoolean() ? shown + random.nextInt(100) : -1;
            for (int k = 0; k < frozen; k++) {
                if (k == frozen / 2 && setTo >= 0) clock.sync(setTo, clock.globalTicks());
                clock.hold(a);
                check(a.tickTime() == tick, "hold: tickTime moved while frozen");
                check(a.shown() >= shown, "hold: shown went back");
                shown = a.shown();
            }
            check(a.count() == count + frozen, "hold: tick count " + a.count() + " after " + frozen + " frozen ticks from " + count);
            check(setTo < 0 || a.shown() == Math.max(setTo, a.shown()) && a.shown() >= setTo, "hold: shown " + a.shown() + " did not follow the time set to " + setTo);
            long before = a.shown();
            clock.window(a.shown());
            clock.tick(a, random.nextDouble());
            check(a.shown() > before && a.tickTime() == tick + 1, "hold: first tick after the freeze");
        }
    }

    /** Verifies Clock.join advances the survivor past both merged clocks while keeping tickTime. */
    private static void join(Random random) {
        boolean rising = true, fell = false;
        for (int i = 0; i < 20_000; i++) {
            long game = 1_000_000L + 100L * i;
            Clock clock = new Clock(game, (int) game);
            Clock.Own a = clock.fresh();
            Clock.Own b = clock.fresh();
            for (int w = 1; w <= 30; w++) {
                clock.sync(game + w, (int) (game + w));
                for (int k = random.nextInt(3); k > 0; k--) clock.tick(a, random.nextDouble());
                for (int k = random.nextInt(3); k > 0; k--) clock.tick(b, random.nextDouble());
            }
            long shown = Math.max(a.shown(), b.shown());
            int count = Math.max(a.count(), b.count());
            long tickTime = a.tickTime();
            Clock.Own control = a.copy();
            Clock.join(a, b);
            if (a.tickTime() != tickTime) rising = false;
            double u = random.nextDouble();
            clock.tick(a, u);
            clock.tick(control, u);
            if (a.shown() <= shown || a.count() <= count) rising = false;
            if (control.shown() <= b.shown() || control.count() <= b.count()) fell = true;
        }
        System.out.println("clock join: survivor later than both after merge=" + rising + ", fall without join seen=" + fell);
        check(rising, "after join shown time and tick count rise for both areas, tickTime kept");
        check(fell, "without join the victim's area can go back (the R18 case)");
    }

    /** Verifies shown time is monotonic, bounded behind global, and hits % 20 near 1/20. */
    private static void shown(Random random, int every) {
        Clock clock = new Clock(1_000_000, 0);
        Clock.Own own = clock.fresh();
        Clock.Own fast = clock.fresh();
        long ticks = 0, hits = 0, longestMiss = 0, miss = 0, skips = 0;
        long last = own.shown();
        boolean rising = true, close = true;
        for (int w = 0; w < 400_000; w++) {
            clock.tick(fast, random.nextDouble());
            clock.window(Math.max(own.shown(), fast.shown()));
            int step = every == 0 ? 1 + random.nextInt(30) : Math.max(every, 1);
            if (every > 0 && w % step != 0) continue;
            if (every == 0 && random.nextInt(step) != 0) continue;
            int repeat = every == -1 ? random.nextInt(3) : 1;
            for (int k = 0; k < repeat; k++) {
            long before = clock.global();
            long s = before - ownSeen(own);
            long prev = own.shown();
            clock.tick(own, random.nextDouble());
            if (own.shown() - prev > 1) skips++;
            ticks++;
            if (own.shown() <= last) rising = false;
            if (before - own.shown() > 2 && before - own.shown() >= Math.max(s, 1)) close = false;
            last = own.shown();
            if (own.shown() % 20 == 0) {
                hits++;
                longestMiss = Math.max(longestMiss, miss);
                miss = 0;
            } else {
                miss++;
            }
            }
        }
        double rate = (double) hits / ticks;
        System.out.printf("clock every=%s regionTicks=%d hitRate=%.4f (original 0.0500) longestMiss=%d skippedValues=%.1f%% rising=%s closerThanS=%s%n",
            every == 0 ? "1..30" : every == -1 ? "0..2 per window" : every, ticks, rate, longestMiss, 100.0 * skips / ticks, rising, close);
        check(rising, "shown time rises, every " + every);
        check(close, "shown time less than s behind, every " + every);
        check(rate > 0.04 && rate < 0.06, "hit rate of % 20 near 1/20, every " + every + ": " + rate);
        check(longestMiss < 400, "% 20 never locked out, every " + every + ": " + longestMiss);
    }

    private static long ownSeen(Clock.Own o) {
        return o.seen;
    }

    /** Verifies tick count steps by +1 or jumps by COUNT_JUMP when behind. */
    private static void count(Random random) {
        Clock clock = new Clock(0, 0);
        Clock.Own own = clock.fresh();
        boolean steps = true;
        int jumps = 0;
        long maxBehind = 0;
        for (int w = 0; w < 200_000; w++) {
            clock.window(own.shown());
            if (w % 5 != 0) continue;
            int before = own.count();
            clock.tick(own, random.nextDouble());
            int d = own.count() - before;
            if (d != 1 && d != 1 + Clock.COUNT_JUMP) steps = false;
            if (d > 1) jumps++;
            maxBehind = Math.max(maxBehind, clock.globalTicks() - own.count());
        }
        System.out.printf("clock count: steps of 1 or 241 only=%s jumps=%d maxBehind=%d%n", steps, jumps, maxBehind);
        check(steps, "tick count goes +1 or +241");
        check(jumps > 0 && maxBehind < Clock.COUNT_JUMP + 5, "tick count jumps and stays within 240 of the server's");
    }

    /** Verifies scheduled-tick delays survive cross-clock conversion, save, load, and shift. */
    private static void delays(Random random) {
        Clock clock = new Clock(500_000, 0);
        Clock.Own a = clock.fresh();
        Clock.Own b = new Clock.Own(500_000 - 50_000, 500_000 - 50_000, 0);
        boolean ok = true;
        for (int i = 0; i < 100_000; i++) {
            long delay = 1 + random.nextInt(100);
            for (int k = random.nextInt(5); k > 0; k--) {
                clock.window(a.shown());
                clock.tick(a, random.nextDouble());
                if (random.nextBoolean()) clock.tick(b, random.nextDouble());
            }
            long trigger = Clock.schedule(a.shown(), a.shown() + delay, b);
            if (trigger - b.tickTime() != delay) ok = false;
            long saved = Clock.save(trigger, b);
            long loaded = Clock.unpack(saved, a);
            if (loaded - a.tickTime() != delay) ok = false;
            long shifted = Clock.shift(loaded, a, b);
            if (shifted - b.tickTime() != delay) ok = false;
        }
        System.out.println("clock delays across clocks 50,000 apart, save, load and shift kept: " + ok);
        check(ok, "delays kept across clocks");
    }
}
