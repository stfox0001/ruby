package rustcore.mixin.free;

import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.RelativeMovement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Part 1e for the teleports of players across levels (/tp, the spectator camera in another level). ServerPlayer overrides the teleport
 * of rustcore.mixin.free.PortalMixin: it adds a POST_TELEPORT ticket in the target level and then calls teleportTo(ServerLevel, x, y, z,
 * yRot, xRot), which changes the dimension through changeDimension. The stopAll comes before the ticket. In the player's own level both
 * only teleport through the connection, a move inside the level.
 */
@Mixin(ServerPlayer.class)
abstract class PlayerTeleportMixin {
    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDLjava/util/Set;FF)Z", at = @At("HEAD"))
    private void rustcore$stopForTeleport(ServerLevel level, double x, double y, double z, Set<RelativeMovement> relative, float yRot, float xRot,
                                          CallbackInfoReturnable<Boolean> cir) {
        if (level != ((ServerPlayer) (Object) this).level()) Threads.stopAll("dimension");
    }

    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDFF)V", at = @At("HEAD"))
    private void rustcore$stopForPlainTeleport(ServerLevel level, double x, double y, double z, float yRot, float xRot, CallbackInfo ci) {
        if (level != ((ServerPlayer) (Object) this).level()) Threads.stopAll("dimension");
    }
}
