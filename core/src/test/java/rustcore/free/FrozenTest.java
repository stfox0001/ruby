package rustcore.free;

import static rustcore.free.ModelTest.check;

/**
 * ISOLATE: a frozen region (its tick threw with -Druby.isolate=on) never ticks again, never merges with new or live land, passes
 * its frozen state to parts that split off, does not stop the window, and goes as its land unloads; land loaded later is a fresh region.
 */
final class FrozenTest {
    private FrozenTest() {}

    private static long k(int x) {
        return Land.key(x, 0);
    }

    static void run() {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        Land land = new Land(gate, new Clock(1000, 0), () -> {});
        land.add(k(0));
        land.add(k(1));
        land.add(k(10));
        Region a = land.owner(k(0)), b = land.owner(k(10));
        check(a != b && a == land.owner(k(1)), "frozen: two regions");
        a.freeze();
        Ctx ca = new Ctx("A", false), cb = new Ctx("B", false);
        check(!gate.beginTick(ca, a), "frozen: a frozen region does not begin a tick");
        check(gate.beginTick(cb, b), "frozen: a live region still ticks");
        gate.endTick(cb);

        // New land next to the frozen region does not join it.
        land.add(k(2));
        Region c = land.owner(k(2));
        check(c != a && !c.frozen() && !a.retired(), "frozen: land next to it starts a live region, " + c);
        check(a.sections().size() == 2 && land.owner(k(1)) == a, "frozen: its land is unchanged");
        land.add(k(4));
        check(land.owner(k(4)) == c, "frozen: further land joins the live neighbour");
        land.add(k(8));
        check(land.owner(k(8)) == b, "frozen: land near B joins B");
        // A section between two live regions merges them, the frozen one stays out.
        land.add(k(6));
        Region m = land.owner(k(6));
        check(!m.frozen() && land.owner(k(2)) == m && land.owner(k(10)) == m, "frozen: the live regions merged, " + m);
        check(!a.retired() && a.frozen() && a.sections().size() == 2, "frozen: the frozen region was not merged");
        check(land.audit() == null, "frozen: land audit with a frozen neighbour closer than JOIN: " + land.audit());

        // A frozen region that splits: both parts stay frozen.
        land.add(k(20));
        land.add(k(22));
        land.add(k(24));
        Region d = land.owner(k(20));
        check(land.owner(k(24)) == d, "frozen: one region of three sections");
        d.freeze();
        land.remove(k(22));
        Region e = land.owner(k(24));
        check(e != d && d.frozen() && e.frozen(), "frozen: the parts split off stay frozen, " + d + " " + e);
        check(!gate.beginTick(new Ctx("E", false), e), "frozen: a split-off part does not tick");
        check(land.audit() == null, "frozen: land audit after the split: " + land.audit());

        // The window still takes every region, frozen ones included.
        gate.windowPark(true);
        check(gate.tryTakeAll(), "frozen: the window takes all regions");
        gate.releaseWindow();
        check(gate.beginTick(cb, m), "frozen: live regions tick after the window");
        gate.endTick(cb);

        // Unloaded, the frozen land goes; loaded again it is a fresh live region.
        land.remove(k(0));
        land.remove(k(1));
        check(a.retired() && !land.regions().contains(a), "frozen: the frozen region ends with its land");
        land.add(k(0));
        Region f = land.owner(k(0));
        check(f != a && !f.frozen(), "frozen: land loaded again is a live region");
        check(gate.beginTick(ca, f), "frozen: and it ticks");
        gate.endTick(ca);
        check(land.audit() == null, "frozen: final land audit: " + land.audit());
        System.out.println("frozen done");
    }
}
