package rustcore.mixin.cells;

import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.cells.Presence;
import rustcore.region.Phase;

/** Invalidates Presence snapshots when entities become visible or stop ticking in loaded chunks. */
@Mixin(PersistentEntitySectionManager.class)
abstract class VisibleMixin {
    @Inject(method = "startTracking", at = @At("HEAD"))
    private void rustcore$cellsVisible(EntityAccess entity, CallbackInfo ci) {
        // Enqueue before Presence.changed() so readers seeing the new counter also see the entity.
        if (rustcore.region.FreeCells.ON) rustcore.free.FreeLevel.becameVisible(entity);
        if (Phase.cellWave || rustcore.region.FreeCells.ON) Presence.changed();
    }

    /** Tracks entities leaving tick lists while remaining visible in non-ticking chunks. */
    @Inject(method = "stopTicking", at = @At("HEAD"))
    private void rustcore$cellsStopTicking(EntityAccess entity, CallbackInfo ci) {
        if (rustcore.region.FreeCells.ON) rustcore.free.FreeLevel.becameVisible(entity);
    }
}
