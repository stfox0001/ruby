package rustcore.free;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A ConcurrentHashMap that answers a null key as the original HashMap does (absent), instead of throwing: level.getEntity((UUID) null)
 * returns null in the original, and mods rely on it. Null keys are never stored (no entity has a null UUID).
 */
final class NullKeyMap<K, V> extends ConcurrentHashMap<K, V> {
    NullKeyMap(Map<? extends K, ? extends V> from) {
        super(Math.max(16, from.size() * 2));
        putAll(from);
    }

    NullKeyMap() {}

    @Override
    public V get(Object key) {
        return key == null ? null : super.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
        return key != null && super.containsKey(key);
    }

    @Override
    public V getOrDefault(Object key, V defaultValue) {
        return key == null ? defaultValue : super.getOrDefault(key, defaultValue);
    }

    @Override
    public V remove(Object key) {
        return key == null ? null : super.remove(key);
    }

    @Override
    public boolean remove(Object key, Object value) {
        return key != null && value != null && super.remove(key, value);
    }
}
