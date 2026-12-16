package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): TrackPropagator.onRailAdded and onRailRemoved mutate Create.RAILWAYS and TrackGraph from block
 * ticks and block removals on region threads. Both take the shared Create railway Gate.Lane for the rest of the unit.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.track.TrackPropagator", remap = false)
abstract class CreateTrackPropagatorMixin {
    @Inject(method = "onRailRemoved", at = @At("HEAD"), remap = false)
    private static void rustcore$railRemoved(CallbackInfo ci) {
        Threads.createRailway();
    }

    @Inject(method = "onRailAdded", at = @At("HEAD"), remap = false)
    private static void rustcore$railAdded(CallbackInfoReturnable<?> cir) {
        Threads.createRailway();
    }
}
