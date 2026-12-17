package rustcore.mixin.region;

import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Relative;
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

    /** A transfer may wake the player or detach its camera before teleport(). */
    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDLjava/util/Set;FFZ)Z", at = @At("HEAD"))
    private void rustcore$playerTeleportsAcross(ServerLevel level, double x, double y, double z, Set<Relative> relative, float yRot,
                                                float xRot, boolean resetCamera, CallbackInfoReturnable<Boolean> cir) {
        if (level != ((ServerPlayer) (Object) this).level()) Phase.holdAll(Why.DIMENSION);
    }

    // Registration precedes the ticket refresh and resetEmptyTime; a pearl can be in another region.
    @Inject(method = {"registerEnderPearl", "deregisterEnderPearl", "saveEnderPearls"}, at = @At("HEAD"))
    private void rustcore$pearlChange(CallbackInfo ci) {
        Phase.holdAll(Why.PLAYER);
    }

    @Inject(method = "getEnderPearls", at = @At("HEAD"))
    private void rustcore$pearlWalk(CallbackInfoReturnable<Set<net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl>> cir) {
        Phase.holdAll(Why.PLAYER);
    }
}
