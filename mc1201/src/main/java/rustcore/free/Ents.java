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
    /** The thread of the open walk ({@link #forEach}), set with iterated; seen by others through the gate lock as iterated is. */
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
            // AllTheLeaks (EntityTickListMixin.atl$clearPassive) clears the original's passive map after the walk, so the old copy
            // holds no removed entities. Only memory: ensureActiveIsNotIterated clears passive before it is used again.
            passive.clear();
        }
    }

    /**
     * A walk for callers other than the region's own entity loop (RegionTickList.forEach: a mod walking ServerLevel.entityTickList). A
     * region can give its unit back in the middle of its entity walk (RegionThread.yieldItem), and whoever then has the region (an
     * ENTER, the STOP, a Server thread step) may walk the list; the original would not throw there (its caller is outside the entity loop),
     * so that walk goes over a copy of the entities as they are now, without touching the open walk. The thread whose own walk is open
     * still gets the original's UnsupportedOperationException.
     */
    void forEachOutside(Consumer<Entity> c) {
        if (iterated == null || walker == Thread.currentThread()) {
            forEach(c);
            return;
        }
        for (Entity e : new java.util.ArrayList<>(active.values())) c.accept(e);
    }

    /** The live values; only for reading, and not while somebody may change the list. */
    Collection<Entity> values() {
        return active.values();
    }
}
