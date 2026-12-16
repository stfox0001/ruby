package rustcore.free;

import static rustcore.free.ModelTest.check;

/**
 * When FOLD happens (plan section 9): one region alone for 10 s folds; a folded world with two parts unfolds after 5 s; a short
 * moment does neither. Scheduled ticks keep their delays through fold and unfold. Single thread, times given by the test.
 */
final class FoldTest {
    private FoldTest() {}

    static void run() {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        Clock clock = new Clock(5000, 0);
        Land land = new Land(gate, clock, () -> steps.poll(gate));
        Fold fold = new Fold(land);
        long s = 1_000_000_000L;

        long a = Land.key(0, 0), b = Land.key(100, 0);
        land.add(a);
        Region r = land.owner(a);
        // Let the region's private clock run ahead of the shared one, then schedule a tick 30 ticks ahead.
        for (int i = 0; i < 500; i++) clock.tick(r.clock, 0.5);
        Part.Tick t = r.part(a).schedule(1, r.clock.tickTime() + 30, r.clock, null);

        fold.check(0);
        fold.check(9 * s);
        check(!land.folded(), "fold: not folded after 9 s alone");
        fold.check(10 * s);
        check(land.folded(), "fold: folded after 10 s alone");
        Region f = land.owner(a);
        check(f != r && f.part(a).scheduled() == 1 && t.trigger() - f.clock.tickTime() == 30, "fold: tick keeps its delay of 30 on the folded clock");

        // A second part far away: unfold only after 5 s of two parts.
        land.add(b);
        check(land.owner(b) == f, "fold: new land joins the folded world");
        fold.check(11 * s);
        fold.check(15 * s);
        check(land.folded(), "fold: still folded 4 s after the second part");
        fold.check(16 * s);
        check(!land.folded() && land.regions().size() == 2, "fold: unfolded into 2 regions after 5 s, got " + land.regions().size());
        Region back = land.owner(a);
        check(back.part(a).scheduled() == 1 && t.trigger() - back.clock.tickTime() == 30, "fold: tick keeps its delay after unfold");

        // A short moment alone does not fold.
        land.remove(b);
        fold.check(20 * s);
        fold.check(25 * s);
        land.add(b);
        fold.check(31 * s);
        check(!land.folded(), "fold: 5 s alone, then two again: not folded");
        check(land.audit() == null, "fold: land rules hold: " + land.audit());
        System.out.println("fold done: folds=" + land.folds + " unfolds=" + land.unfolds);
        single();
    }

    /** Lockstep (Land.single): far land joins the one region, nothing splits, the last section ends it and new land starts one. */
    private static void single() {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        Land land = new Land(gate, new Clock(5000, 0), () -> steps.poll(gate));
        land.single = true;
        long a = Land.key(0, 0), b = Land.key(125, 0), c = Land.key(-300, 40), m = Land.key(1, 0);
        land.add(a);
        land.add(b);
        land.add(c);
        land.add(m);
        Region r = land.owner(a);
        check(land.regions().size() == 1 && land.owner(b) == r && land.owner(c) == r && land.merges == 0, "single: far land in one region without merges, got " + land.regions().size());
        land.remove(m);
        land.splitCheck(r);
        check(land.regions().size() == 1 && land.splits == 0 && land.audit() == null, "single: no split: " + land.audit());
        land.remove(a);
        land.remove(b);
        land.remove(c);
        check(land.regions().isEmpty(), "single: the last section ends the region");
        land.add(b);
        check(land.regions().size() == 1 && land.audit() == null, "single: new land starts one region");
        System.out.println("single done");
    }
}
