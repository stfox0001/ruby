package rustcore.mixin.region;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The test mod writes to plain static maps on every path search, which races. Off in all modes, so that they stay comparable. */
@Pseudo
@Mixin(targets = "hordelab.PathLab", remap = false)
abstract class PathLabMixin {
    @Inject(method = {"begin", "end"}, at = @At("HEAD"), cancellable = true, remap = false)
    private static void rustcore$noPathLab(CallbackInfo ci) {
        ci.cancel();
    }
}
