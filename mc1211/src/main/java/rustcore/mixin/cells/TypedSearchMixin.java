package rustcore.mixin.cells;

import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.cells.Presence;
import rustcore.region.Phase;
import rustcore.region.Region;

/** Cells: a typed search that leaves its cell and cannot find anything returns at once, without stopping the others (see Presence). */
@Mixin(EntitySectionStorage.class)
abstract class TypedSearchMixin {
    @Inject(method = "getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)V", at = @At("HEAD"), cancellable = true)
    private void rustcore$cellsTyped(EntityTypeTest<?, ?> test, AABB box, AbortableIterationConsumer<?> consumer, CallbackInfo ci) {
        if (!Phase.cellWave) return;
        Region r = Phase.region();
        if (r == null || !r.cells() || r.exclusive() || r.owner(box) == r.id()) return;
        if (Presence.absent(test.getBaseClass(), box)) ci.cancel();
    }
}
