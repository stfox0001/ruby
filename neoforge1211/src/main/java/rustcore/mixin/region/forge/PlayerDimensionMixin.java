package rustcore.mixin.region.forge;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.DimensionTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/**
 * NeoForge 1.21.1: changeDimension(DimensionTransition) of players (Forge 1.20.1: the ITeleporter overload). Was in
 * rustcore.mixin.region.PlayerMixin. Only when the player really leaves its level, as region.fabric.PlayerDimensionMixin.
 */
@Mixin(ServerPlayer.class)
abstract class PlayerDimensionMixin {
    @Inject(method = "changeDimension(Lnet/minecraft/world/level/portal/DimensionTransition;)Lnet/minecraft/world/entity/Entity;", at = @At("HEAD"))
    private void rustcore$playerChangesDimension(DimensionTransition transition, CallbackInfoReturnable<Entity> cir) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (!self.isRemoved() && transition.newLevel() != null && transition.newLevel().dimension() != self.serverLevel().dimension()) {
            Phase.holdAll(Why.DIMENSION);
        }
    }
}
