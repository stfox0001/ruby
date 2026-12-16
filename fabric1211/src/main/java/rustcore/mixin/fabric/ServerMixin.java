package rustcore.mixin.fabric;

import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.RustCore;

/**
 * Fabric without Fabric API: the server events that Forge sends, at the same places (Fabric API uses the same ones).
 * Forge: rustcore.loader.forge.RustCoreForge.
 */
@Mixin(MinecraftServer.class)
abstract class ServerMixin {
    /** Forge's ServerAboutToStartEvent comes inside initServer, before the levels load; this comes just before it, on the same thread. */
    @Inject(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;initServer()Z"))
    private void rustcore$aboutToStart(CallbackInfo ci) {
        RustCore.start();
    }

    /** Forge's ServerStartedEvent comes right after initServer; Fabric API's SERVER_STARTED at buildServerStatus, just after it too. */
    @Inject(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;buildServerStatus()Lnet/minecraft/network/protocol/status/ServerStatus;", ordinal = 0))
    private void rustcore$started(CallbackInfo ci) {
        RustCore.started((MinecraftServer) (Object) this);
    }

    /** Forge's ServerTickEvent END is the last thing of tickServer. */
    @Inject(method = "tickServer", at = @At("TAIL"))
    private void rustcore$tickEnd(BooleanSupplier haveTime, CallbackInfo ci) {
        RustCore.tick((MinecraftServer) (Object) this);
    }

    /** Forge's ServerStoppedEvent comes right before onServerExit, after stopServer. */
    @Inject(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;onServerExit()V"))
    private void rustcore$stopped(CallbackInfo ci) {
        RustCore.stop();
    }
}
