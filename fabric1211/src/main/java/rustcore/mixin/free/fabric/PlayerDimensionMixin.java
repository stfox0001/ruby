package rustcore.mixin.free.fabric;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.DimensionTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Fabric: the vanilla changeDimension. Part 1e: ServerPlayer overrides changeDimension; the same stopAll before any original code.
 * 1.21: only when the player really leaves its level. For the same dimension ServerPlayer.changeDimension only teleports the player
 * through its connection (ServerPlayer.java:856-863), a move inside the level.
 */
@Mixin(ServerPlayer.class)
abstract class PlayerDimensionMixin {
    @Inject(method = "changeDimension(Lnet/minecraft/world/level/portal/DimensionTransition;)Lnet/minecraft/world/entity/Entity;", at = @At("HEAD"))
    private void rustcore$stopForDimension(DimensionTransition transition, CallbackInfoReturnable<Entity> cir) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (!self.isRemoved() && transition.newLevel() != null && transition.newLevel().dimension() != self.serverLevel().dimension()) {
            Threads.stopAll("dimension");
        }
    }
}
