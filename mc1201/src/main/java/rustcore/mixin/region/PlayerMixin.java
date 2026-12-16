package rustcore.mixin.region;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** What a player does here reaches lists of the whole server. */
@Mixin(ServerPlayer.class)
abstract class PlayerMixin {
    @Inject(method = "die", at = @At("HEAD"))
    private void rustcore$playerDies(CallbackInfo ci) {
        Phase.holdAll(Why.PLAYER);
    }

    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDFF)V", at = @At("HEAD"))
    private void rustcore$playerTeleports(CallbackInfo ci) {
        Phase.holdAll(Why.PLAYER);
    }
}
