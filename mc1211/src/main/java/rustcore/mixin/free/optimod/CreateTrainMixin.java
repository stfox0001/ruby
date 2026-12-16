package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): Train tick and track detachment read and mutate TrackGraph, SignalEdgeGroup and global train state.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.Train", remap = false)
abstract class CreateTrainMixin {
    @Inject(method = {"earlyTick", "tick", "detachFromTracks"}, at = @At("HEAD"), remap = false)
    private void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }
}
