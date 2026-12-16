package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): EdgePointManager adds and removes stations, signals and observers on TrackEdge EdgeData and
 * queues sync packets.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.EdgePointManager", remap = false)
abstract class CreateEdgePointManagerMixin {
    @Inject(method = {"onEdgePointAdded", "onEdgePointRemoved"}, at = @At("HEAD"), remap = false)
    private static void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }
}
