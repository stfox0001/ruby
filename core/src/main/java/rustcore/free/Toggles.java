package rustcore.free;

import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * R2: the redstone torch burnout history (RedstoneTorchBlock.RECENT_TOGGLES, one list per level in the original) is kept per region in
 * free mode. When land changes owner, its toggles go with it, moved onto the new owner's clock. The original list is in time order and
 * pruned from its head, so the target list is kept in time order too. A holder that never ticks (VOID) must be given the shared time as
 * its "now", not its own clock, which stands still: else parked toggles come back as fresh as they left.
 */
public final class Toggles {
    /** RedstoneTorchBlock.RECENT_TOGGLE_TIMER: a toggle older than this is pruned before the next count. */
    public static final long RECENT = 60L;

    /** Makes the same toggle at another time. */
    public interface Shift<T> {
        T at(T toggle, long when);
    }

    private Toggles() {}

    /**
     * Moves the toggles that take accepts (all if take is null) from one history to another. fromNow is the source's current time,
     * delta the target's current time minus it. Toggles already expired at the source are dropped: the original would prune them
     * before its next count.
     */
    public static <T> void move(List<T> from, List<T> to, Predicate<? super T> take, ToLongFunction<? super T> when, Shift<T> shift,
            long fromNow, long delta) {
        if (from.isEmpty() || from == to) return;
        boolean added = false;
        Iterator<T> it = from.iterator();
        while (it.hasNext()) {
            T t = it.next();
            if (take != null && !take.test(t)) continue;
            it.remove();
            long w = when.applyAsLong(t);
            if (fromNow - w > RECENT) continue;
            to.add(delta == 0 ? t : shift.at(t, w + delta));
            added = true;
        }
        if (added) to.sort((a, b) -> Long.compare(when.applyAsLong(a), when.applyAsLong(b)));
    }
}
