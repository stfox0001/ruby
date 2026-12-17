package rustcore.free;

import java.util.function.Consumer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;

/** Stands in ServerLevel.entityTickList: each entity is in the list of the region that owns its position (VOID without land). */
final class RegionTickList extends EntityTickList {
    private final FreeLevel fl;
    /** The inherited active map, every listed entity, for mods that read it (rustcore.free.Listed). */
    private final Listed listed = new Listed();

    RegionTickList(FreeLevel fl) {
        this.fl = fl;
        ((rustcore.mixin.free.ActiveAccess) (Object) this).rustcore$setActive(listed);
    }

    @Override
    public void add(Entity e) {
        FreeEntity f = (FreeEntity) e;
        RegionData old = f.rustcore$zone();
        if (old != null) {
            Threads.touch(old);
            old.ents.remove(e);
            // Still listed by another level (should not happen: a level removes before another adds): move the count too.
            if (old.fl != fl) {
                old.fl.tickList.listed.unlisted(e);
                old.fl.listed.decrementAndGet();
                fl.listed.incrementAndGet();
            }
        } else {
            fl.listed.incrementAndGet();
        }
        RegionData d = fl.zoneOf(e);
        Threads.touch(d);
        d.ents.add(e);
        f.rustcore$zone(d);
        listed.listed(e);
    }

    @Override
    public void remove(Entity e) {
        FreeEntity f = (FreeEntity) e;
        RegionData old = f.rustcore$zone();
        if (old == null) return;
        Threads.touch(old);
        old.ents.remove(e);
        f.rustcore$zone(null);
        old.fl.listed.decrementAndGet();
        old.fl.tickList.listed.unlisted(e);
    }

    @Override
    public boolean contains(Entity e) {
        return ((FreeEntity) e).rustcore$zone() != null;
    }

    /** Only for callers other than the level tick, which the region ticks replace (a region yielded mid-walk: Ents.forEachOutside). */
    @Override
    public void forEach(Consumer<Entity> c) {
        for (RegionData d : fl.all()) d.ents.forEachOutside(c);
    }
}
