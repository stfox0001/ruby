package rustcore.mixin.free.fabric;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.TeleportTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/** Stop other regions before a player crosses dimensions. Same-level moves use the movement hooks. */
@Mixin(ServerPlayer.class)
abstract class PlayerDimensionMixin {
    @Inject(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)Lnet/minecraft/server/level/ServerPlayer;", at = @At("HEAD"))
    private void rustcore$stopForDimension(TeleportTransition transition, CallbackInfoReturnable<ServerPlayer> cir) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (!self.isRemoved() && transition.newLevel() != null && transition.newLevel().dimension() != self.serverLevel().dimension()) {
            Threads.stopAll("dimension");
        }
    }
}
