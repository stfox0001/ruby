package rustcore.mixin.cells;

import net.minecraft.world.level.lighting.DynamicGraphMinFixedPoint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Whether the village distances of the POI manager have updates queued. */
@Mixin(DynamicGraphMinFixedPoint.class)
public interface GraphAccess {
    @Invoker("hasWork")
    boolean rustcore$hasWork();
}
