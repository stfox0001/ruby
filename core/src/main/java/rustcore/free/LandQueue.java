package rustcore.free;

import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Land changes waiting for a window, in the order they came (chunks loaded to FULL or unloaded while regions tick). Only the Server thread
 * uses it.
 *
 * <p>A window held by the STOP may have regions stopped in the middle of their tick. Land must never
 * change for such a region (RegionThread.enter: a region thread that is inside a tick relies on its land staying as it is, and Ents and the
 * tick lists of a region that walks them must not be moved), so only the changes whose involved regions are all parked at their tick end
 * may be applied then. They are applied in order up to the first one that involves a region stopped mid-tick; that one and every later one
 * stay queued ("merge later"), so the land always goes through the same states as when every change is applied at once, only some of them
 * later. A new section next to a slow region therefore stays in VOID until that region is parked (its owed park, at the latest).
 */
public final class LandQueue {
    public static final int ADD = 1, REMOVE = 2;

    /** Applies one change (the game side: Land.add or Land.remove and what follows from it). */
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

    /**
     * The regions this change would hold, given the land as it is now: for an ADD of a section without land the regions it joins
     * (Land.joining: within JOIN or of its pin group; none means a new region, which is parked by birth); for a REMOVE its owner (the split
     * that may follow only cuts that region). A change that does nothing (an ADD of a section that has land, a REMOVE of one without) holds
     * nothing. VOID is held too, but VOID never ticks.
     */
    public static Set<Region> involved(Land land, int kind, long section) {
        if (kind == ADD) return land.hasLand(section) ? Set.of() : land.joining(section);
        if (!land.hasLand(section)) return Set.of();
        Set<Region> one = new LinkedHashSet<>();
        one.add(land.owner(section));
        return one;
    }

    /** Applies every change in order. */
    public int drain(Apply apply) {
        int n = 0;
        long[] o;
        while ((o = ops.poll()) != null) {
            apply.apply((int) o[0], o[1]);
            n++;
        }
        return n;
    }

    /**
     * Applies the changes in order while every region the next one involves passes {@code parked}; stops at the first that does not (it and
     * all later ones stay queued, in order). Returns how many were applied.
     */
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

    /**
     * The regions that keep queued changes back: those of the first queued change that fail {@code parked}, and (looked at with the land as
     * it is now, so only an estimate for changes after the first) those of the later ones. They get an owed park.
     */
    public Set<Region> blockers(Land land, Predicate<Region> parked) {
        Set<Region> out = new LinkedHashSet<>();
        for (long[] o : ops) for (Region r : involved(land, (int) o[0], o[1])) if (!parked.test(r)) out.add(r);
        return out;
    }
}
