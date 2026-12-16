package rustcore.free;

import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import java.util.Collection;
import java.util.function.Consumer;
import net.minecraft.world.entity.Entity;

/** The entity list of one region, with the semantics of the original EntityTickList: changes during a walk go to a copy. */
final class Ents {
    private Int2ObjectLinkedOpenHashMap<Entity> active = new Int2ObjectLinkedOpenHashMap<>();
    private Int2ObjectLinkedOpenHashMap<Entity> passive = new Int2ObjectLinkedOpenHashMap<>();
    private Int2ObjectMap<Entity> iterated;

    private void ensureActiveIsNotIterated() {
        if (iterated == active) {
            passive.clear();
            for (Int2ObjectMap.Entry<Entity> e : Int2ObjectMaps.fastIterable(active)) passive.put(e.getIntKey(), e.getValue());
            Int2ObjectLinkedOpenHashMap<Entity> t = active;
            active = passive;
            passive = t;
        }
    }

    void add(Entity e) {
        ensureActiveIsNotIterated();
        active.put(e.getId(), e);
    }

    void remove(Entity e) {
        ensureActiveIsNotIterated();
        active.remove(e.getId());
    }

    boolean contains(Entity e) {
        return active.get(e.getId()) == e;
    }

    int size() {
        return active.size();
    }

    boolean walking() {
        return iterated != null;
    }

    void forEach(Consumer<Entity> c) {
        if (iterated != null) throw new UnsupportedOperationException("Only one concurrent iteration supported");
        iterated = active;
        try {
            for (Entity e : active.values()) c.accept(e);
        } finally {
            iterated = null;
            // AllTheLeaks (EntityTickListMixin.atl$clearPassive) clears the original's passive map after the walk, so the old copy
            // holds no removed entities. Only memory: ensureActiveIsNotIterated clears passive before it is used again.
            passive.clear();
        }
    }

    /** The live values; only for reading, and not while somebody may change the list. */
    Collection<Entity> values() {
        return active.values();
    }
}
