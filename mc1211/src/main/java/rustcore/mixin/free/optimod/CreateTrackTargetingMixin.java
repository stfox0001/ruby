package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): TrackTargetingBehaviour.createEdgePoint and determineGraphLocation run during station, signal and
 * observer block entity ticks on region threads, iterating Create.RAILWAYS.trackNetworks and attaching edge points to TrackGraph.
 * TrackTargetingBehaviour.tick itself is not hooked so that ticks with an already-resolved edgePoint do not take the lane needlessly.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.track.TrackTargetingBehaviour", remap = false)
abstract class CreateTrackTargetingMixin {
    @Inject(method = {"createEdgePoint", "determineGraphLocation"}, at = @At("HEAD"), remap = false)
    private void rustcore$ret(CallbackInfoReturnable<?> cir) {
        Threads.createRailway();
    }
}
