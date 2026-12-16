package rustcore.mixin.free.forge;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Global;

/**
 * Forge only (R16): runServer fires ServerStoppingEvent right after its loop, long before stopServer. The region pool ends before it, so
 * the mods' stopping handlers run with nothing ticking, as in the original. Fabric: free.ServerLoopMixin ends it before stopServer.
 */
@Mixin(MinecraftServer.class)
abstract class StoppingMixin {
    @Inject(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraftforge/server/ServerLifecycleHooks;handleServerStopping(Lnet/minecraft/server/MinecraftServer;)V", remap = false))
    private void rustcore$stopRegionsBeforeStopping(CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }
}
