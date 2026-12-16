package rustcore.mixin.cells;

import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.cells.Presence;
import rustcore.region.Phase;

/** An entity becomes visible to searches: the snapshot of Presence is no longer complete. */
@Mixin(PersistentEntitySectionManager.class)
abstract class VisibleMixin {
    @Inject(method = "startTracking", at = @At("HEAD"))
    private void rustcore$cellsVisible(EntityAccess entity, CallbackInfo ci) {
        // Free regions also outside waves (C2): an entity added after a region took its list (by its players-first tick, say) must turn
        // that region's presence off, though no wave is open yet.
        // Part 1e: a later region tick before the next window builds its presence with this entity (rustcore.free.RegionTick.cells).
        // Queued before CHANGES moves, so a presence that sees the new count also finds the entity in the queue.
        if (rustcore.region.FreeCells.ON) rustcore.free.FreeLevel.becameVisible(entity);
        if (Phase.cellWave || rustcore.region.FreeCells.ON) Presence.changed();
    }

    /**
     * Part 1e: an entity that leaves the tick lists but stays visible (into a loaded chunk that does not tick entities) is in no tick
     * list any more; a later region tick before the next window still builds its presence with it. Entities new since the window are
     * already queued by startTracking; this only adds an entity counted by another region at the window that came onto this land into a
     * chunk that does not tick entities. A removal also passes here; removed entities are not kept.
     */
    @Inject(method = "stopTicking", at = @At("HEAD"))
    private void rustcore$cellsStopTicking(EntityAccess entity, CallbackInfo ci) {
        if (rustcore.region.FreeCells.ON) rustcore.free.FreeLevel.becameVisible(entity);
    }
}
