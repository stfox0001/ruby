package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): TrackGraph holds unsynchronized HashMaps/IdentityHashMaps/ArrayLists shared across all dimensions
 * and regions. All readers and mutators take the shared Create railway Gate.Lane.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.TrackGraph", remap = false)
abstract class CreateTrackGraphMixin {
    @Inject(method = {
        "addPoint", "tickPoints", "invalidateBounds", "loadNode", "addNode", "transferAll",
        "transfer", "connectNodes", "disconnectNodes", "deferIntersectionUpdate",
        "resolveIntersectingEdgeGroups", "markDirty"
    }, at = @At("HEAD"), remap = false)
    private void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }

    @Inject(method = {
        "getPoint", "getPoints", "removePoint", "getBounds", "getNodes", "locateNode",
        "getNode", "createNodeIfAbsent", "addNodeIfAbsent", "removeNode", "findDisconnectedGraphs",
        "isEmpty", "getConnectionsFrom", "getConnection", "putConnection", "distanceToLocationSqr", "write"
    }, at = @At("HEAD"), remap = false)
    private void rustcore$ret(CallbackInfoReturnable<?> cir) {
        Threads.createRailway();
    }
}
