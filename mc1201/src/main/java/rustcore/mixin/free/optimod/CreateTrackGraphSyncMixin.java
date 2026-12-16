package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): TrackGraphSync batches graph mutations into queuedPackets and currentGraphSyncPacket on
 * Create.RAILWAYS.sync. All sync calls take the shared Create railway Gate.Lane.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.TrackGraphSync", remap = false)
abstract class CreateTrackGraphSyncMixin {
    @Inject(method = {
        "serverTick", "nodeAdded", "edgeAdded", "pointAdded", "pointRemoved",
        "nodeRemoved", "graphSplit", "graphRemoved", "edgeDataChanged", "sendFullGraphTo"
    }, at = @At("HEAD"), remap = false)
    private void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }
}
