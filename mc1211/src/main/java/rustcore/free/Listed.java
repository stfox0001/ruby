package rustcore.free;

import it.unimi.dsi.fastutil.ints.AbstractInt2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectCollection;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectIterators;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.entity.Entity;

/** Exposes a concurrent view of entities that tick so mods reading the inherited active map still see vanilla membership and insertion
 * order.
 * Walk a snapshot; external writes affect only the compatibility view, not tick ownership. */
final class Listed extends AbstractInt2ObjectMap<Entity> {
    /** An entity with its place in the insertion order. */
    private record Slot(long seq, Entity e) {}

    private final ConcurrentHashMap<Integer, Slot> map = new ConcurrentHashMap<>();
    private final AtomicLong next = new AtomicLong();

    void listed(Entity e) {
        put(e.getId(), e);
    }

    void unlisted(Entity e) {
        map.computeIfPresent(e.getId(), (k, s) -> s.e == e ? null : s);
    }

    @Override
    public Entity get(int key) {
        Slot s = map.get(key);
        return s == null ? defRetValue : s.e;
    }

    @Override
    public boolean containsKey(int key) {
        return map.containsKey(key);
    }

    @Override
    public Entity put(int key, Entity value) {
        Entity[] old = new Entity[1];
        map.compute(key, (k, s) -> {
            if (s == null) return new Slot(next.getAndIncrement(), value);
            old[0] = s.e;
            return new Slot(s.seq, value);
        });
        return old[0] == null ? defRetValue : old[0];
    }

    @Override
    public Entity remove(int key) {
        Slot old = map.remove(key);
        return old == null ? defRetValue : old.e;
    }

    @Override
    public void clear() {
        map.clear();
    }

    @Override
    public int size() {
        return map.size();
    }

    @Override
    public boolean isEmpty() {
        return map.isEmpty();
    }

    /** The entries in insertion order, as they were when the walk started. */
    private List<Map.Entry<Integer, Slot>> ordered() {
        List<Map.Entry<Integer, Slot>> l = new ArrayList<>(map.entrySet());
        l.sort(Comparator.comparingLong(en -> en.getValue().seq));
        return l;
    }

    @Override
    public ObjectCollection<Entity> values() {
        return new AbstractObjectCollection<>() {
            @Override
            public ObjectIterator<Entity> iterator() {
                Iterator<Map.Entry<Integer, Slot>> it = ordered().iterator();
                return new ObjectIterator<>() {
                    Map.Entry<Integer, Slot> last;

                    @Override
                    public boolean hasNext() {
                        return it.hasNext();
                    }

                    @Override
                    public Entity next() {
                        last = it.next();
                        return last.getValue().e;
                    }

                    @Override
                    public void remove() {
                        map.remove(last.getKey(), last.getValue());
                    }
                };
            }

            @Override
            public int size() {
                return map.size();
            }
        };
    }

    @Override
    public ObjectSet<Int2ObjectMap.Entry<Entity>> int2ObjectEntrySet() {
        return new AbstractObjectSet<>() {
            @Override
            public ObjectIterator<Int2ObjectMap.Entry<Entity>> iterator() {
                Iterator<Map.Entry<Integer, Slot>> it = ordered().iterator();
                return new ObjectIterator<>() {
                    Map.Entry<Integer, Slot> last;

                    @Override
                    public boolean hasNext() {
                        return it.hasNext();
                    }

                    @Override
                    public Int2ObjectMap.Entry<Entity> next() {
                        last = it.next();
                        return new BasicEntry<>(last.getKey(), last.getValue().e);
                    }

                    @Override
                    public void remove() {
                        map.remove(last.getKey(), last.getValue());
                    }
                };
            }

            @Override
            public int size() {
                return map.size();
            }
        };
    }
}
