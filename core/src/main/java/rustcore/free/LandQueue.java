package rustcore.free;

import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;

/** Queues server-thread land changes in order, applying only the prefix whose affected regions are parked.
 * An earlier blocked change prevents later ones from overtaking it so mid-tick owners keep their land. */
public final class LandQueue {
    public static final int ADD = 1, REMOVE = 2;

    public interface Apply {
        void apply(int kind, long section);
    }

    private final ArrayDeque<long[]> ops = new ArrayDeque<>();

    public void add(int kind, long section) {
        ops.add(new long[] {kind, section});
    }

    public boolean isEmpty() {
        return ops.isEmpty();
    }

    public int size() {
        return ops.size();
    }

    public long[] peek() {
        return ops.peek();
    }

    public long[] poll() {
        return ops.poll();
    }

    /** Returns regions affected by the op (joining regions for ADD, current owner for REMOVE, or empty if no-op). */
    public static Set<Region> involved(Land land, int kind, long section) {
        if (kind == ADD) return land.hasLand(section) ? Set.of() : land.joining(section);
        if (!land.hasLand(section)) return Set.of();
        Set<Region> one = new LinkedHashSet<>();
        one.add(land.owner(section));
        return one;
    }

    public int drain(Apply apply) {
        int n = 0;
        long[] o;
        while ((o = ops.poll()) != null) {
            apply.apply((int) o[0], o[1]);
            n++;
        }
        return n;
    }

    /** Applies queued ops in order until one involves an unparked region; returns count applied. */
    public int drain(Land land, Predicate<Region> parked, Apply apply) {
        int n = 0;
        long[] o;
        while ((o = ops.peek()) != null) {
            for (Region r : involved(land, (int) o[0], o[1])) if (!parked.test(r)) return n;
            ops.poll();
            apply.apply((int) o[0], o[1]);
            n++;
        }
        return n;
    }

    /** Returns unparked regions blocking queued ops (estimated against current land). */
    public Set<Region> blockers(Land land, Predicate<Region> parked) {
        Set<Region> out = new LinkedHashSet<>();
        for (long[] o : ops) for (Region r : involved(land, (int) o[0], o[1])) if (!parked.test(r)) out.add(r);
        return out;
    }
}
