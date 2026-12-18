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
    /** Thread holding the active walk; published through the gate lock alongside iterated. */
    private Thread walker;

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
        walker = Thread.currentThread();
        try {
            for (Entity e : active.values()) c.accept(e);
        } finally {
            iterated = null;
            walker = null;
            passive.clear();
        }
    }

    /** Walks a snapshot if another thread yielded mid-iteration; same-thread re-entry still throws as in vanilla. */
    void forEachOutside(Consumer<Entity> c) {
        if (iterated == null || walker == Thread.currentThread()) {
            forEach(c);
            return;
        }
        for (Entity e : new java.util.ArrayList<>(active.values())) c.accept(e);
    }

    Collection<Entity> values() {
        return active.values();
    }
}
