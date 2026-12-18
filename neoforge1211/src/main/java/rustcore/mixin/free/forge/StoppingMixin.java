package rustcore.mixin.free.forge;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Global;

/** NeoForge only: stops the region pool before ServerStoppingEvent fires after the server loop,
 * so mod stopping handlers run with no regions ticking (matching vanilla). */
@Mixin(MinecraftServer.class)
abstract class StoppingMixin {
    @Inject(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/neoforged/neoforge/server/ServerLifecycleHooks;handleServerStopping(Lnet/minecraft/server/MinecraftServer;)V", remap = false))
    private void rustcore$stopRegionsBeforeStopping(CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }
}
