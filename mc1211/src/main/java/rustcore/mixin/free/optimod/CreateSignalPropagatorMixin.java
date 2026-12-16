package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): SignalPropagator walks TrackGraph edges and mutates Create.RAILWAYS.signalEdgeGroups, EdgeData,
 * SignalBoundary and Train.updateSignalBlocks.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.signal.SignalPropagator", remap = false)
abstract class CreateSignalPropagatorMixin {
    @Inject(method = {"onSignalRemoved", "notifySignalsOfNewNode", "propagateSignalGroup", "walkSignals", "notifyTrains"}, at = @At("HEAD"), remap = false)
    private static void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }

    @Inject(method = "collectChainedSignals", at = @At("HEAD"), remap = false)
    private static void rustcore$ret(CallbackInfoReturnable<?> cir) {
        Threads.createRailway();
    }
}
