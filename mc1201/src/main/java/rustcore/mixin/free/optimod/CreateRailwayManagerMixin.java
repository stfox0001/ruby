package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): GlobalRailwayManager holds server-wide trackNetworks, signalEdgeGroups, trains and sync.
 * All readers, mutators and tick entry points take the shared Create railway Gate.Lane.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.GlobalRailwayManager", remap = false)
abstract class CreateRailwayManagerMixin {
    @Inject(method = {
        "playerLogin", "levelLoaded", "cleanUp", "markTracksDirty", "addTrain", "removeTrain",
        "putGraphWithDefaultGroup", "putGraph", "removeGraphAndGroup", "removeGraph",
        "updateSplitGraph", "tick"
    }, at = @At("HEAD"), remap = false)
    private void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }

    @Inject(method = {"getOrCreateGraph", "getGraph", "getGraphs"}, at = @At("HEAD"), remap = false)
    private void rustcore$ret(CallbackInfoReturnable<?> cir) {
        Threads.createRailway();
    }
}
