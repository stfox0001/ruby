package rustcore.mixin.region;

import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.RelativeMovement;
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

    /** 1.21: across levels this calls changeDimension(DimensionTransition) (ServerPlayer.java:1661-1668); the hold comes first, as in 1.20.1. */
    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDFF)V", at = @At("HEAD"))
    private void rustcore$playerTeleports(CallbackInfo ci) {
        Phase.holdAll(Why.PLAYER);
    }

    /**
     * The override of Entity.teleportTo with relative movements (/tp, the spectator camera in another level): it adds a POST_TELEPORT
     * ticket in the target level before it calls the teleport above, so across levels the hold comes at its HEAD. In the player's own level
     * it only teleports through the connection, a move inside the level (Phase.move).
     */
    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDLjava/util/Set;FF)Z", at = @At("HEAD"))
    private void rustcore$playerTeleportsAcross(ServerLevel level, double x, double y, double z, Set<RelativeMovement> relative, float yRot,
                                                float xRot, CallbackInfoReturnable<Boolean> cir) {
        if (level != ((ServerPlayer) (Object) this).level()) Phase.holdAll(Why.DIMENSION);
    }
}
