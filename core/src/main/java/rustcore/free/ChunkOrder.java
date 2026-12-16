package rustcore.free;

import java.util.ArrayList;
import java.util.Collections;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;

/** Snapshot in holder order across the whole level. Eligibility is tested only after shuffle. */
final class ChunkOrder {
    private ChunkOrder() {}

    static <H, T> ArrayList<T> collect(Iterable<H> holders, int capacity, Function<H, T> ticking) {
        ArrayList<T> list = new ArrayList<>(capacity);
        for (H holder : holders) {
            T entry = ticking.apply(holder);
            if (entry != null) list.add(entry);
        }
        return list;
    }

    /** Collections.shuffle's descending swaps, taking bounded draws directly from Level.random. */
    static void shuffle(ArrayList<?> list, IntUnaryOperator nextInt) {
        for (int i = list.size(); i > 1; --i) Collections.swap(list, i - 1, nextInt.applyAsInt(i));
    }
}
