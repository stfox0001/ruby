package rustcore.free;

import it.unimi.dsi.fastutil.ints.AbstractInt2ObjectMap;
import it.unimi.dsi.fastutil.ints.AbstractIntSet;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.AbstractObjectCollection;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import java.util.Iterator;
import java.util.Map;

/** Shares the entity ID map between region threads with lock-free lookups.
 * Walks use a snapshot in vanilla insertion order, including selectors, all-entity queries and mob counts. */
final class SafeIntMap<V> extends AbstractInt2ObjectMap<V> {
    private final OrderedIdMap<V> map = new OrderedIdMap<>();

    SafeIntMap(Map<Integer, V> from) {
        for (Map.Entry<Integer, V> e : from.entrySet()) map.put(e.getKey(), e.getValue());
    }

    /** Walks a copy in insertion order; remove() takes the last entry out of the map. */
    private class Walk {
        private final Iterator<Map.Entry<Integer, V>> it = map.entries().iterator();
        private Map.Entry<Integer, V> last;

        public boolean hasNext() {
            return it.hasNext();
        }

        Map.Entry<Integer, V> step() {
            last = it.next();
            return last;
        }

        public void remove() {
            if (last == null) throw new IllegalStateException();
            map.remove(last.getKey());
            last = null;
        }
    }

    private final class EntryWalk extends Walk implements ObjectIterator<Int2ObjectMap.Entry<V>> {
        @Override
        public Int2ObjectMap.Entry<V> next() {
            Map.Entry<Integer, V> e = step();
            return new AbstractInt2ObjectMap.BasicEntry<>(e.getKey(), e.getValue());
        }
    }

    private final class KeyWalk extends Walk implements IntIterator {
        @Override
        public int nextInt() {
            return step().getKey();
        }
    }

    private final class ValueWalk extends Walk implements ObjectIterator<V> {
        @Override
        public V next() {
            return step().getValue();
        }
    }

    @Override
    public V get(int key) {
        return map.get(key);
    }

    @Override
    public V put(int key, V value) {
        return map.put(key, value);
    }

    @Override
    public V remove(int key) {
        return map.remove(key);
    }

    @Override
    public boolean containsKey(int key) {
        return map.containsKey(key);
    }

    @Override
    public int size() {
        return map.size();
    }

    @Override
    public boolean isEmpty() {
        return map.size() == 0;
    }

    @Override
    public void clear() {
        map.clear();
    }

    @Override
    public ObjectSet<Int2ObjectMap.Entry<V>> int2ObjectEntrySet() {
        return new AbstractObjectSet<>() {
            @Override
            public ObjectIterator<Int2ObjectMap.Entry<V>> iterator() {
                return new EntryWalk();
            }

            @Override
            public int size() {
                return map.size();
            }
        };
    }

    @Override
    public IntSet keySet() {
        return new AbstractIntSet() {
            @Override
            public IntIterator iterator() {
                return new KeyWalk();
            }

            @Override
            public int size() {
                return map.size();
            }

            @Override
            public boolean contains(int k) {
                return map.containsKey(k);
            }
        };
    }

    @Override
    public ObjectCollection<V> values() {
        return new AbstractObjectCollection<>() {
            @Override
            public ObjectIterator<V> iterator() {
                return new ValueWalk();
            }

            @Override
            public int size() {
                return map.size();
            }
        };
    }
}
