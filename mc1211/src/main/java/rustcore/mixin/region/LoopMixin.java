package rustcore.mixin.region;

import net.minecraft.server.MinecraftServer;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;

/** A worker runs inside the tick, where the original does a task for the server at once. */
@Mixin(BlockableEventLoop.class)
abstract class LoopMixin {
    @Inject(method = "isSameThread", at = @At("HEAD"), cancellable = true)
    private void rustcore$sameThread(CallbackInfoReturnable<Boolean> cir) {
        if (Phase.worker() && (Object) this instanceof MinecraftServer) cir.setReturnValue(true);
    }
}
