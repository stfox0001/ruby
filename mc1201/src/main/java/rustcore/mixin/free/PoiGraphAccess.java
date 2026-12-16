package rustcore.mixin.free;

import net.minecraft.world.level.lighting.DynamicGraphMinFixedPoint;
import net.minecraft.world.level.lighting.LeveledPriorityQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The update queue of a DynamicGraphMinFixedPoint: PoiManager.sectionsToVillage only reads when the village distance tracker's queue is
 * empty (runUpdates returns at once then), so it may share the POI LEAF read lock (rustcore.free.Threads.villageQuiet).
 */
@Mixin(DynamicGraphMinFixedPoint.class)
public interface PoiGraphAccess {
    @Accessor("priorityQueue")
    LeveledPriorityQueue rustcore$leafQueue();
}
