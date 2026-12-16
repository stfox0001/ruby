package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * R2: redstone torch toggle history per region (Toggles.move on land changes) counts the same as the original's one list per level,
 * also when the regions' clocks differ and when land is unloaded into VOID (which never ticks) for longer than the 60-tick window.
 * Also checks that the test notices a VOID whose "now" stands still (its own clock) instead of the shared time.
 */
final class ToggleTest {
    private record E(int pos, long when) {}

    private static final int VOID = 2;
    private static final long START = 1000;

    private ToggleTest() {}

    static void run() {
        for (long off : new long[] {0, 37, -25, 400}) {
            boolean caught = false;
            for (int seed = 1; seed <= 5; seed++) {
                run(seed, off, false);
                caught |= !run(seed, off, true);
            }
            check(caught, "toggle offset " + off + ": the test does not notice a VOID clock that stands still");
        }
        System.out.println("toggle done");
    }

    /** The holder's current time: regions have their own clock, VOID the shared time t (or a frozen one, to check the test). */
    private static long now(int r, long t, long[] offset, boolean frozen) {
        if (r == VOID) return frozen ? START : t;
        return t + offset[r];
    }

    /** Returns whether every burnout result matched the original; checks only when frozen is false. */
    private static boolean run(int seed, long off, boolean frozen) {
        Random random = new Random(seed * 1_000_003L + off);
        // The original: one list per level, on the level's clock t.
        List<E> ref = new ArrayList<>();
        List<List<E>> lists = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        long[] offset = {-3, off};
        int[] owner = new int[6];
        for (int p = 0; p < owner.length; p++) owner[p] = random.nextInt(2);
        boolean same = true, sorted = true, left = true;
        int burnouts = 0, reloads = 0;
        for (long t = START; t < 60_000; t++) {
            int roll = random.nextInt(80), from = -1, to = -1;
            if (roll == 0) {
                from = VOID;
                to = random.nextInt(2);
            } else if (roll < 8) {
                from = random.nextInt(2);
                to = random.nextInt(3);
                if (to == from) to = VOID;
            }
            if (from >= 0) {
                Set<Integer> moved = new HashSet<>();
                for (int p = 0; p < owner.length; p++) if (owner[p] == from && random.nextBoolean()) moved.add(p);
                long fromNow = now(from, t, offset, frozen), toNow = now(to, t, offset, frozen);
                Toggles.move(lists.get(from), lists.get(to), e -> moved.contains(e.pos), E::when, (e, w) -> new E(e.pos, w), fromNow,
                    toNow - fromNow);
                for (int p : moved) owner[p] = to;
                if (from == VOID && !moved.isEmpty()) reloads++;
                for (E e : lists.get(from)) left &= !moved.contains(e.pos);
                for (List<E> l : lists) sorted &= sorted(l);
            }
            int ticks = random.nextInt(3);
            for (int k = 0; k < ticks; k++) {
                int p = random.nextInt(owner.length);
                int r = owner[p];
                if (r == VOID) continue; // unloaded: no tick
                boolean add = random.nextBoolean();
                long now = now(r, t, offset, frozen);
                List<E> own = lists.get(r);
                prune(ref, t);
                prune(own, now);
                if (add) {
                    ref.add(new E(p, t));
                    own.add(new E(p, now));
                }
                int a = count(ref, p), b = count(own, p);
                if (a >= 8) burnouts++;
                same &= Math.min(a, 8) == Math.min(b, 8);
            }
        }
        if (!frozen) {
            String what = "toggle seed " + seed + " offset " + off;
            check(same, what + ": burnout count differs from one list per level");
            check(sorted, what + ": a history is out of time order");
            check(left, what + ": a moved toggle stayed with the old holder");
            check(burnouts > 0, what + ": the test never reached 8 toggles");
            check(reloads > 0, what + ": the test never brought land back from VOID");
        }
        return same;
    }

    /** RedstoneTorchBlock.tick: drops toggles older than 60 from the head. */
    private static void prune(List<E> list, long now) {
        while (!list.isEmpty() && now - list.get(0).when > Toggles.RECENT) list.remove(0);
    }

    /** RedstoneTorchBlock.isToggledTooFrequently: toggles of this position. */
    private static int count(List<E> list, int pos) {
        int n = 0;
        for (E e : list) if (e.pos == pos) n++;
        return n;
    }

    private static boolean sorted(List<E> list) {
        for (int i = 1; i < list.size(); i++) if (list.get(i - 1).when > list.get(i).when) return false;
        return true;
    }
}
