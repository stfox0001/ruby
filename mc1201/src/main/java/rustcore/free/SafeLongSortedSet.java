package rustcore.free;

import it.unimi.dsi.fastutil.longs.AbstractLongSortedSet;
import it.unimi.dsi.fastutil.longs.LongBidirectionalIterator;
import it.unimi.dsi.fastutil.longs.LongComparator;
import it.unimi.dsi.fastutil.longs.LongSortedSet;
import java.util.Collection;
import java.util.Iterator;
import java.util.NavigableSet;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * Part 1e, safe map of plan section 6: a LongSortedSet on a ConcurrentSkipListSet, for the section ids of the entity storage, which
 * region threads walk (entity searches) while others add and remove sections. Views are live, iteration never fails.
 */
final class SafeLongSortedSet extends AbstractLongSortedSet {
    private final NavigableSet<Long> set;

    SafeLongSortedSet(Collection<Long> from) {
        set = new ConcurrentSkipListSet<>(from);
    }

    private SafeLongSortedSet(NavigableSet<Long> view, boolean isView) {
        set = view;
    }

    @Override
    public boolean add(long k) {
        return set.add(k);
    }

    @Override
    public boolean remove(long k) {
        return set.remove(k);
    }

    @Override
    public boolean contains(long k) {
        return set.contains(k);
    }

    @Override
    public int size() {
        return set.size();
    }

    @Override
    public boolean isEmpty() {
        return set.isEmpty();
    }

    @Override
    public void clear() {
        set.clear();
    }

    private static LongBidirectionalIterator of(Iterator<Long> it) {
        return new LongBidirectionalIterator() {
            @Override
            public boolean hasNext() {
                return it.hasNext();
            }

            @Override
            public long nextLong() {
                return it.next();
            }

            @Override
            public boolean hasPrevious() {
                throw new UnsupportedOperationException();
            }

            @Override
            public long previousLong() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void remove() {
                it.remove();
            }
        };
    }

    @Override
    public LongBidirectionalIterator iterator() {
        return of(set.iterator());
    }

    @Override
    public LongBidirectionalIterator iterator(long fromElement) {
        return of(set.tailSet(fromElement, false).iterator());
    }

    @Override
    public LongSortedSet subSet(long fromElement, long toElement) {
        return new SafeLongSortedSet(set.subSet(fromElement, true, toElement, false), true);
    }

    @Override
    public LongSortedSet headSet(long toElement) {
        return new SafeLongSortedSet(set.headSet(toElement, false), true);
    }

    @Override
    public LongSortedSet tailSet(long fromElement) {
        return new SafeLongSortedSet(set.tailSet(fromElement, true), true);
    }

    @Override
    public LongComparator comparator() {
        return null;
    }

    @Override
    public long firstLong() {
        return set.first();
    }

    @Override
    public long lastLong() {
        return set.last();
    }
}
