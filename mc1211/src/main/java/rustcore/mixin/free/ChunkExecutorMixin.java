package rustcore.mixin.free;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;

/** Part 1d (plan section 4): queued chunk steps run at the head of the chunk executor's pollTask, so also inside managedBlock. */
@Mixin(targets = "net.minecraft.server.level.ServerChunkCache$MainThreadExecutor")
abstract class ChunkExecutorMixin {
    @Inject(method = "pollTask", at = @At("HEAD"), cancellable = true)
    private void rustcore$steps(CallbackInfoReturnable<Boolean> cir) {
        if (Global.pollSteps()) cir.setReturnValue(true);
    }
}
