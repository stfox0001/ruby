package rustcore.mixin.free;

import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.AutosaveSpread;

/** Marks the timed autosave of tickServer; any other save is whole before it returns. */
@Mixin(MinecraftServer.class)
abstract class AutosaveServerMixin {
    @Inject(method = "tickServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;saveEverything(ZZZ)Z"))
    private void rustcore$autosave(BooleanSupplier time, CallbackInfo ci) {
        AutosaveSpread.begin();
    }

    @Inject(method = "tickServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;saveEverything(ZZZ)Z", shift = At.Shift.AFTER))
    private void rustcore$autosaved(BooleanSupplier time, CallbackInfo ci) {
        AutosaveSpread.end();
    }
}
