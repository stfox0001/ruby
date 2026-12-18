package rustcore.ordered;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Exercises paired timing decisions and claim reuse offline. A failing kind must not erase the benefit of a paying one; optional
 * native-path cases are switch-gated. */
public final class PayModelTest {
    static final List<String> FAILED = java.util.Collections.synchronizedList(new ArrayList<>());

    private PayModelTest() {}

    static void check(boolean ok, String what) {
        if (!ok) {
            FAILED.add(what);
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] args) throws Exception {
        if (!OrderedFlag.ON) {
            System.out.println("FAIL run with -Druby.ordered=on");
            System.exit(2);
        }
        int seeds = args.length > 0 ? Integer.parseInt(args[0]) : 5;
        flip();
        for (double factor : new double[] {1.50, 1.25, 1.10, 1.05, 1.02, 1.00}) neverSlower(factor, seeds, 1.01, "slow");
        neverSlower(0.70, seeds, 0.75, "fast");
        neverSlower(0.85, seeds, 0.92, "fast");
        changing(seeds);
        smallGain(seeds);
        kinds();
        kindNoise();
        blame();
        inherit();
        grown();
        memory();
        ClaimTest.run();
        finish();
    }

    /** A small-group failure does not block a later crowd; the same crowd waits out its backoff. */
    static void grown() {
        PayModel m = new PayModel();
        long t = 0;
        for (; t < 400 && !m.backedOff(t); t++) m.tickEnd(t, m.tickOn(t), 1000L * 100 * (m.on() ? 2 : 1), 100);
        check(m.backedOff(t), "grown: the small group backed off");
        for (int i = 0; i < 100; i++, t++) m.tickEnd(t, m.tickOn(t), 1000L * 150, 150);
        check(m.backedOff(t), "grown: half as many again is no new crowd");
        for (int i = 0; i < PayModel.GROWN_TICKS; i++, t++) m.tickEnd(t, m.tickOn(t), 1000L * 2000, 2000);
        check(!m.backedOff(t), "grown: a crowd is judged afresh");
        long from = t;
        for (; t < from + 400 && !m.backedOff(t); t++) m.tickEnd(t, m.tickOn(t), 1000L * 2000 * (m.on() ? 2 : 1), 2000);
        check(m.backedOff(t), "grown: the crowd backed off too");
        for (int i = 0; i < 300; i++, t++) m.tickEnd(t, m.tickOn(t), 1000L * 2000, 2000);
        check(m.backedOff(t), "grown: the same crowd waits for its backoff");
    }

    static void finish() {
        System.out.printf("%s: %s%n", FAILED.isEmpty() ? "ALL PASSED" : "FAILED", FAILED);
        System.exit(FAILED.isEmpty() ? 0 : 1);
    }

    /** Verifies dense-then-sparse baseline cadence and sparse-only cadence after passing. */
    static void flip() {
        PayModel m = new PayModel();
        int on = 0;
        for (long t = 0; t < 320; t++) {
            boolean o = m.tickOn(t);
            check(o == (t % (t < PayModel.DENSE ? PayModel.DENSE_EVERY : PayModel.BASELINE_EVERY) != 0), "flip: tick " + t + " on=" + o);
            check(!o || m.kindOn(Kind.CROWD), "flip: crowd allowed on an on tick");
            check(o || !m.kindOn(Kind.SLAB), "flip: nothing allowed on a baseline tick");
            check(!m.kindOn(Kind.PATHSPEC), "flip: pathspec is opt-in");
            if (o) on++;
            m.tickEnd(t, o, 1000L * 500, 500);
        }
        check(on == 292, "flip: 292 of 320 ticks on (24 dense and 4 sparse baselines), was " + on);

        PayModel p = new PayModel();
        int[] offIn = new int[4];
        for (long t = 0; t < 4 * PayModel.JUDGE; t++) {
            boolean o = p.tickOn(t);
            if (!o && !p.backedOff(t)) offIn[(int) (t / PayModel.JUDGE)]++;
            p.tickEnd(t, o, o ? 700L * 500 : 1000L * 500, 500);
        }
        System.out.printf("flip: baseline ticks per %d-tick window while passing: %s%n", PayModel.JUDGE, java.util.Arrays.toString(offIn));
        check(offIn[0] == 37, "flip: the first window is dense (" + offIn[0] + " baselines)");
        for (int w = 1; w < 4; w++) check(offIn[w] <= PayModel.JUDGE / PayModel.BASELINE_EVERY + 1, "flip: after a pass only sparse baselines (" + offIn[w] + " in window " + w + ")");
    }

    static double base(Random r) {
        double c = 1000 * Math.exp(0.15 * r.nextGaussian());
        return r.nextInt(200) == 0 ? c * 3 : c;
    }

    /** Simulates ticks where on-ticks cost factor * off; returns model cost / always-off cost. */
    static double simulate(long seed, int ticks, java.util.function.LongToDoubleFunction factor) {
        Random r = new Random(seed);
        PayModel m = new PayModel();
        int entities = 500;
        double with = 0, without = 0;
        for (long t = 0; t < ticks; t++) {
            double off = base(r) * entities;
            boolean on = m.tickOn(t);
            double cost = on ? off * factor.applyAsDouble(t) : off;
            with += cost;
            without += off;
            m.tickEnd(t, on, (long) cost, entities);
        }
        return with / without;
    }

    static void neverSlower(double factor, int seeds, double limit, String what) {
        double worst = 0, sum = 0;
        for (int s = 1; s <= seeds; s++) {
            double ratio = simulate(s, 30_000, t -> factor);
            worst = Math.max(worst, ratio);
            sum += ratio;
        }
        System.out.printf("never slower: %s kind x%.2f -> with model x%.4f on average, worst x%.4f (limit x%.2f)%n", what, factor, sum / seeds, worst, limit);
        check(worst <= limit, String.format("never slower: %s kind x%.2f cost x%.4f, limit x%.2f", what, factor, worst, limit));
    }

    /** Fast then slow workload: model must keep early gain and then back off. */
    static void changing(int seeds) {
        double worst = 0;
        for (int s = 1; s <= seeds; s++) {
            double ratio = simulate(100 + s, 30_000, t -> t < 10_000 ? 0.7 : 1.3);
            worst = Math.max(worst, ratio);
        }
        System.out.printf("never slower: fast then slow -> worst x%.4f (oracle about x0.903)%n", worst);
        check(worst <= 0.92, String.format("never slower: fast then slow cost x%.4f", worst));
    }

    /** Paired judge must keep a modest gain under drifting tick times. */
    static void smallGain(int seeds) {
        double worst = 0;
        for (int s = 1; s <= seeds; s++) {
            Random r = new Random(500 + s);
            PayModel m = new PayModel();
            double drift = 0, with = 0, without = 0;
            for (long t = 0; t < 30_000; t++) {
                drift = 0.995 * drift + 0.02 * r.nextGaussian();
                double off = base(r) * Math.exp(drift) * 500;
                boolean on = m.tickOn(t);
                double cost = on ? off * 0.93 : off;
                with += cost;
                without += off;
                m.tickEnd(t, on, (long) cost, 500);
            }
            worst = Math.max(worst, with / without);
        }
        System.out.printf("never slower: 7 %% gain with drift -> worst x%.4f (oracle about x0.934)%n", worst);
        check(worst <= 0.956, String.format("small gain: a 7 %% gain kept only x%.4f", worst));
    }

    /** Failed window backs off only the unproved kind while keeping a paying kind active. */
    static void blame() {
        Random r = new Random(77);
        PayModel m = new PayModel();
        int onTicks = 0, collidersOn = 0, slabOn = 0;
        for (long t = 0; t < 20_000; t++) {
            boolean on = m.tickOn(t);
            double factor = 1;
            if (on) onTicks++;
            if (m.kindOn(Kind.COLLIDERS)) {
                collidersOn++;
                factor *= 0.85;
                for (int i = 0; i < 100; i++) m.hit(Kind.COLLIDERS, 50);
                m.vanilla(Kind.COLLIDERS, 2000);
                m.spent(Kind.COLLIDERS, 1000);
            }
            if (m.kindOn(Kind.SLAB)) {
                slabOn++;
                factor *= 1.25;
                for (int i = 0; i < 100; i++) m.hit(Kind.SLAB, 0);
            }
            double cost = base(r) * 500 * factor;
            m.tickEnd(t, on, (long) cost, 500);
        }
        System.out.printf("blame: of %d on ticks colliders %d, slab %d%n", onTicks, collidersOn, slabOn);
        check(collidersOn > 0.9 * onTicks, "blame: the paying kind stays on (" + collidersOn + " of " + onTicks + ")");
        check(slabOn < 0.25 * onTicks, "blame: the losing kind goes off, for longer each time (" + slabOn + " of " + onTicks + ")");
    }

    /** Losing kinds turn off and probe again; paying kinds stay on. */
    static void kinds() {
        PayModel m = new PayModel();
        int slabOn = 0, colliderOn = 0, pathOn = 0, crowdOn = 0, onTicks = 0;
        int ticks = 4000;
        for (long t = 0; t < ticks; t++) {
            boolean on = m.tickOn(t);
            if (on) onTicks++;
            if (m.kindOn(Kind.COLLIDERS)) {
                colliderOn++;
                for (int i = 0; i < 100; i++) {
                    if (i < 95) m.hit(Kind.COLLIDERS, 50);
                    else m.miss(Kind.COLLIDERS, PayModel.MISS_OTHER, 2000);
                }
                m.spent(Kind.COLLIDERS, 20_000);
            }
            if (m.kindOn(Kind.SLAB)) {
                slabOn++;
                for (int i = 0; i < 100; i++) {
                    if (i < 90) m.hit(Kind.SLAB, 0);
                    else m.miss(Kind.SLAB, PayModel.MISS_CHANGED, 100);
                }
                m.spent(Kind.SLAB, 20_000);
            }
            if (m.kindOn(Kind.PATH)) {
                pathOn++;
                for (int i = 0; i < 10; i++) {
                    if (i < 3) m.hit(Kind.PATH, 0);
                    else m.miss(Kind.PATH, PayModel.MISS_KEY, -1);
                }
            }
            if (m.kindOn(Kind.CROWD)) crowdOn++;
            m.tickEnd(t, on, 0, 0);
        }
        System.out.printf("kinds: of %d on ticks colliders %d, slab %d, path %d, crowd %d%n", onTicks, colliderOn, slabOn, pathOn, crowdOn);
        check(colliderOn == onTicks, "kinds: a kind that pays stays on (" + colliderOn + " of " + onTicks + ")");
        check(crowdOn == onTicks, "kinds: crowd follows the flip (" + crowdOn + " of " + onTicks + ")");
        check(slabOn > 0 && slabOn < onTicks / 10, "kinds: overhead above savings turns the kind off (" + slabOn + " of " + onTicks + ")");
        if (OrderedFlag.kind(Kind.PATH)) {
            check(pathOn > 0 && pathOn < onTicks / 10, "kinds: hit rate below 50 % turns the kind off (" + pathOn + " of " + onTicks + ")");
            check(pathOn >= 5, "kinds: a kind that is off is probed again (" + pathOn + " on ticks)");
        }

        PayModel u = new PayModel();
        int unused = 0;
        for (long t = 0; t < 2000; t++) {
            boolean on = u.tickOn(t);
            if (u.kindOn(Kind.SLAB)) {
                unused++;
                u.spent(Kind.SLAB, 5_000);
            }
            u.tickEnd(t, on, 0, 0);
        }
        check(unused < 2000 / 3, "kinds: a kind that only costs is turned off (" + unused + " of 2000 ticks)");
    }

    static double slabShare(long seed, double cost, double noise, int ticks, int[] offs) {
        Random r = new Random(seed);
        PayModel m = new PayModel();
        int onTicks = 0, slabOn = 0;
        double perHit = 5, saved = 30_000 * perHit;
        for (long t = 0; t < ticks; t++) {
            boolean on = m.tickOn(t);
            double factor = 1;
            if (on) onTicks++;
            if (m.kindOn(Kind.COLLIDERS)) {
                factor *= 0.85;
                for (int i = 0; i < 100; i++) m.hit(Kind.COLLIDERS, 50);
                m.vanilla(Kind.COLLIDERS, 2000);
                m.spent(Kind.COLLIDERS, 1000);
            }
            if (m.kindOn(Kind.SLAB)) {
                slabOn++;
                for (int i = 0; i < 30_000; i++) m.hit(Kind.SLAB, 0);
                for (int i = 0; i < 4; i++) m.vanilla(Kind.SLAB, Math.round(perHit * Math.exp(0.1 * r.nextGaussian())));
                m.spent(Kind.SLAB, Math.max(0, Math.round(cost * saved * (1 + noise * r.nextGaussian()))));
            }
            m.tickEnd(t, on, (long) (base(r) * 500 * factor), 500);
        }
        String report = m.report();
        int at = report.indexOf("slab=");
        offs[0] = at < 0 ? 0 : Integer.parseInt(report.substring(report.indexOf(",off", at) + 4).split(" ")[0]);
        return (double) slabOn / onTicks;
    }

    /** Per-kind judge must tolerate noisy per-tick overhead without dropping a paying kind. */
    static void kindNoise() {
        double[][] cases = {{0.95, 0.3, 0.80}, {0.90, 0.3, 0.90}, {0.80, 0.3, 0.95}, {0.90, 0.5, 0.80}, {0.80, 0.5, 0.90}};
        int[] offs = new int[1];
        for (double[] c : cases) {
            double worst = 1;
            int worstOffs = 0;
            for (int seed = 1; seed <= 3; seed++) {
                double share = slabShare(900 + seed, c[0], c[1], 24_000, offs);
                if (share < worst) {
                    worst = share;
                    worstOffs = offs[0];
                }
            }
            System.out.printf("kind noise: slab cost x%.2f, noise %.0f %% -> on in %.1f %% of on ticks (worst seed, %d kind-offs)%n", c[0], 100 * c[1], 100 * worst, worstOffs);
            check(worst >= c[2], String.format("kind noise: slab x%.2f noise %.0f %% on only %.1f %%, wanted %.0f %%", c[0], 100 * c[1], 100 * worst, 100 * c[2]));
        }
        double losing = slabShare(950, 1.2, 0.3, 24_000, offs);
        System.out.printf("kind noise: losing slab x1.20 -> on in %.1f %% of on ticks (%d kind-offs)%n", 100 * losing, offs[0]);
        check(losing < 0.10, String.format("kind noise: a losing slab stays on %.1f %%", 100 * losing));
    }

    /** Split child inherits its parent's remaining backoff in its own tick coordinates. */
    static void inherit() {
        PayModel fine = new PayModel(), none = new PayModel();
        for (long i = 0; i < 100; i++) fine.tickEnd(i, fine.tickOn(i), 1000L * 2000, 2000);
        none.inherit(fine, 100, 0);
        check(!none.backedOff(1) && !none.backedOff(1_000_000), "inherit: nothing from a parent that never backed off");
        boolean anyOn = false, anyKind = false;
        for (long i = 1; i < 20; i++) {
            anyOn |= none.tickOn(i);
            anyKind |= none.kindOn(Kind.SLAB);
        }
        check(anyOn && anyKind, "inherit: the child and its kinds are tried");
        PayModel parent = new PayModel();
        long t = 0;
        for (; t < 400 && !parent.backedOff(t); t++) {
            boolean on = parent.tickOn(t);
            parent.tickEnd(t, on, on ? 3_000_000 : 1_000_000, 100);
        }
        check(parent.backedOff(t), "inherit: the parent backed off");
        PayModel child = new PayModel();
        child.inherit(parent, t, 0);
        check(!child.tickOn(0) && child.backedOff(10), "inherit: the child starts backed off");
        check(!child.backedOff(PayModel.BACKOFF + 1), "inherit: only for the parent's remaining time");
        PayModel fresh = new PayModel();
        fresh.inherit(new PayModel(), 0, 0);
        fresh.tickOn(0);
        check(fresh.tickOn(1), "inherit: nothing to carry over leaves a model as it was");
    }

    static void memory() {
        long cap = PayModel.MAX_BYTES;
        long before = PayModel.bytes();
        check(PayModel.reserve(cap - before), "memory: up to the cap");
        check(!PayModel.reserve(1), "memory: nothing above the cap");
        PayModel.release(cap - before);
        check(PayModel.bytes() == before, "memory: released");
        check(PayModel.reserve(160 << 10), "memory: a window fits again");
        PayModel.release(160 << 10);
    }
}
