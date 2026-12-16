package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): EdgeData holds per-edge points, intersections and signal groups mutated during rail propagation,
 * signal propagation and station/signal placement.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.EdgeData", remap = false)
abstract class CreateEdgeDataMixin {
    @Inject(method = {
        "setSingleSignalGroup", "refreshIntersectingSignalGroups", "addIntersection",
        "removeIntersection", "removePoint", "addPoint"
    }, at = @At("HEAD"), remap = false)
    private void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }

    @Inject(method = {"getGroupAtPosition", "next"}, at = @At("HEAD"), remap = false)
    private void rustcore$ret(CallbackInfoReturnable<?> cir) {
        Threads.createRailway();
    }
}
