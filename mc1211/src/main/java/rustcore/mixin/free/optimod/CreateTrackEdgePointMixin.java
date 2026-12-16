package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): TrackEdgePoint.removeFromAllGraphs iterates Create.RAILWAYS.trackNetworks and removes edge points
 * when a station, signal or observer block entity is broken on a region thread.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.signal.TrackEdgePoint", remap = false)
abstract class CreateTrackEdgePointMixin {
    @Inject(method = "removeFromAllGraphs", at = @At("HEAD"), remap = false)
    private void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }
}
