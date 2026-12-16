package rustcore.mixin.region;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSortedSet;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Region;
import rustcore.region.Why;

@Mixin(EntitySectionStorage.class)
abstract class SectionSearchMixin<T extends EntityAccess> {
    @Shadow
    @Final
    private Long2ObjectMap<EntitySection<T>> sections;
    @Shadow
    @Final
    private LongSortedSet sectionIds;

    @Inject(method = "forEachAccessibleNonEmptySection", at = @At("HEAD"), cancellable = true)
    private void rustcore$search(AABB box, AbortableIterationConsumer<EntitySection<T>> consumer, CallbackInfo ci) {
        Region r = Phase.region();
        if (r == null) return;
        int owner = r.owner(box);
        if (r.observed()) {
            if (owner != r.id()) r.count(Why.SEARCH, owner);
            return;
        }
        ci.cancel();
        boolean away = owner != r.id(), stop = away && !r.exclusive();
        if (stop && r.cells()) rustcore.cells.Cells.searchCrossed(box);
        if (stop) r.enter(Why.SEARCH, owner);
        else if (away) r.touch(Why.SEARCH, owner);
        try {
            for (EntitySection<T> section : rustcore$sections(box)) if (!section.isEmpty() && consumer.accept(section).shouldAbort()) return;
        } finally {
            if (stop) r.leave();
        }
    }

    /**
     * The walk of the original, but finished before anybody is asked about an entity. The tree belongs to the whole level, and a worker
     * may have to wait while another one changes it.
     */
    @Unique
    private List<EntitySection<T>> rustcore$sections(AABB box) {
        List<EntitySection<T>> found = new ArrayList<>();
        int y0 = SectionPos.posToSectionCoord(box.minY - 4), y1 = SectionPos.posToSectionCoord(box.maxY);
        int z0 = SectionPos.posToSectionCoord(box.minZ - 2), z1 = SectionPos.posToSectionCoord(box.maxZ + 2);
        int x1 = SectionPos.posToSectionCoord(box.maxX + 2);
        for (int x = SectionPos.posToSectionCoord(box.minX - 2); x <= x1; x++) {
            LongIterator ids = sectionIds.subSet(SectionPos.asLong(x, 0, 0), SectionPos.asLong(x, -1, -1) + 1).iterator();
            while (ids.hasNext()) {
                long id = ids.nextLong();
                int y = SectionPos.y(id), z = SectionPos.z(id);
                if (y < y0 || y > y1 || z < z0 || z > z1) continue;
                EntitySection<T> section = sections.get(id);
                if (section != null && !section.isEmpty() && section.getStatus().isAccessible()) found.add(section);
            }
        }
        return found;
    }
}
