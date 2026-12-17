package rustcore.mixin.free;

import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Relative;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/** Stop before waking or resetting the camera for a transfer. */
@Mixin(ServerPlayer.class)
abstract class PlayerTeleportMixin {
    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDLjava/util/Set;FFZ)Z", at = @At("HEAD"))
    private void rustcore$stopForTeleport(ServerLevel level, double x, double y, double z, Set<Relative> relative, float yRot, float xRot, boolean resetCamera,
                                          CallbackInfoReturnable<Boolean> cir) {
        if (level != ((ServerPlayer) (Object) this).level()) Threads.stopAll("dimension");
    }

    // Registration precedes the ticket refresh and resetEmptyTime; a pearl can be in another region.
    @Inject(method = {"registerEnderPearl", "deregisterEnderPearl", "saveEnderPearls"}, at = @At("HEAD"))
    private void rustcore$pearlChange(CallbackInfo ci) {
        Threads.stopAll("ender pearls");
    }

    @Inject(method = "getEnderPearls", at = @At("HEAD"))
    private void rustcore$pearlWalk(CallbackInfoReturnable<Set<net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl>> cir) {
        Threads.stopAll("ender pearls");
    }
}
