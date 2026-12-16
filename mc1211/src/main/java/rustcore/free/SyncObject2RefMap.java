package rustcore.free;

import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;

/** T7: Lithium's sectionEntityMovementTrackers with every method Lithium calls (putIfAbsent, remove, get) under this map's lock. */
final class SyncObject2RefMap<K, V> extends Object2ReferenceOpenHashMap<K, V> {
    SyncObject2RefMap(Object2ReferenceOpenHashMap<K, V> from) {
        super(from);
    }

    @Override
    public synchronized V putIfAbsent(K k, V v) {
        return super.putIfAbsent(k, v);
    }

    @Override
    public synchronized V remove(Object k) {
        return super.remove(k);
    }

    @Override
    public synchronized V get(Object k) {
        return super.get(k);
    }

    @Override
    public synchronized V put(K k, V v) {
        return super.put(k, v);
    }

    @Override
    public synchronized boolean containsKey(Object k) {
        return super.containsKey(k);
    }

    @Override
    public synchronized int size() {
        return super.size();
    }
}
