package rustcore.free;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Part 1e, R17: the order-keeping core of the free-mode entity id lookup (mc1201 SafeIntMap). Vanilla EntityLookup.byId is an
 * Int2ObjectLinkedOpenHashMap, so its walks (@e selectors, getAllEntities, spawn counts) go in the order entities entered the lookup:
 * put on an id already there keeps its place, remove and put again moves it to the end. This keeps that order for many threads.
 * Lookups by id are lock-free (ConcurrentHashMap); changes take the lock and update both maps; walks get a copy taken under the lock,
 * so they never fail while other regions add or remove entities. Null values are not allowed.
 */
public final class OrderedIdMap<V> {
    private final ConcurrentHashMap<Integer, V> byId = new ConcurrentHashMap<>();
    private final LinkedHashMap<Integer, V> order = new LinkedHashMap<>();

    public V get(int key) {
        return byId.get(key);
    }

    public boolean containsKey(int key) {
        return byId.containsKey(key);
    }

    public int size() {
        return byId.size();
    }

    /** A key already there keeps its place (LinkedHashMap in insertion order), as in Int2ObjectLinkedOpenHashMap.put. */
    public synchronized V put(int key, V value) {
        order.put(key, value);
        return byId.put(key, value);
    }

    public synchronized V remove(int key) {
        order.remove(key);
        return byId.remove(key);
    }

    public synchronized void clear() {
        order.clear();
        byId.clear();
    }

    /** The entries in insertion order, copied under the lock. */
    public synchronized List<Map.Entry<Integer, V>> entries() {
        List<Map.Entry<Integer, V>> copy = new ArrayList<>(order.size());
        for (Map.Entry<Integer, V> e : order.entrySet()) copy.add(Map.entry(e.getKey(), e.getValue()));
        return copy;
    }
}
