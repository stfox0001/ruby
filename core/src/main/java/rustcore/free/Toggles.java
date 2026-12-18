package rustcore.free;

import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/** Moves per-region redstone torch burnout history between region clocks while preserving vanilla time order.
 * Non-ticking holders (VOID) must pass the global clock as "now" so parked toggles continue to age. */
public final class Toggles {
    public static final long RECENT = 60L;

    public interface Shift<T> {
        T at(T toggle, long when);
    }

    private Toggles() {}

    /** Moves matching non-expired toggles (all if take is null) to {@code to}, shifting timestamps by {@code delta} and keeping time order. */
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
