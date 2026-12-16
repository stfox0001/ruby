package rustcore.mixin.free;

import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/** C2ME1 (Threads.armSameThreadOnce): the armed isSameThread answers true once. */
@Mixin(BlockableEventLoop.class)
abstract class SameThreadOnceMixin {
    @Inject(method = "isSameThread", at = @At("HEAD"), cancellable = true)
    private void rustcore$once(CallbackInfoReturnable<Boolean> cir) {
        if (Threads.sameThreadOnce()) cir.setReturnValue(true);
    }
}
