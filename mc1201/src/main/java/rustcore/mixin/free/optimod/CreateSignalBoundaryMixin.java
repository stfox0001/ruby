package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): SignalBoundary mutates Create.RAILWAYS.signalEdgeGroups, TrackGraphSync and per-signal maps
 * during signal block entity ticks, placement and removal on region threads.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.signal.SignalBoundary", remap = false)
abstract class CreateSignalBoundaryMixin {
    @Inject(method = {
        "setGroup", "setGroupAndUpdate", "invalidate", "blockEntityAdded",
        "updateBlockEntityPower", "blockEntityRemoved", "onRemoved", "queueUpdate", "cycleSignalType"
    }, at = @At("HEAD"), remap = false)
    private void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }
}
