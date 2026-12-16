package rustcore.mixin.region;

import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Tracked;

/**
 * Keeps the Tracked flag: true at the end of onTrackingStart, false at the end of onTrackingEnd, on both loaders. Forge sets its
 * isAddedToWorld only in addPlayer/addEntity and the loads of the entity manager (not in onTrackingStart) and clears it in onTrackingEnd,
 * so after a section goes tracked, hidden and tracked again it stays false; that is why it is not used.
 */
@Mixin(targets = "net.minecraft.server.level.ServerLevel$EntityCallbacks")
abstract class TrackingMixin {
    @Inject(method = "onTrackingStart(Lnet/minecraft/world/entity/Entity;)V", at = @At("TAIL"))
    private void rustcore$added(Entity entity, CallbackInfo ci) {
        ((Tracked) entity).rustcore$setTracked(true);
    }

    @Inject(method = "onTrackingEnd(Lnet/minecraft/world/entity/Entity;)V", at = @At("TAIL"))
    private void rustcore$removed(Entity entity, CallbackInfo ci) {
        ((Tracked) entity).rustcore$setTracked(false);
    }
}
