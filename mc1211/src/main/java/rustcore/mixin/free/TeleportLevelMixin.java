package rustcore.mixin.free;

import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.LandWait;

/** The same for teleports into another level. */
@Mixin(ServerPlayer.class)
abstract class TeleportLevelMixin {
    @Inject(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)Lnet/minecraft/server/level/ServerPlayer;", at = @At("HEAD"))
    private void rustcore$land(TeleportTransition transition, CallbackInfoReturnable<ServerPlayer> cir) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        if (player.isRemoved() || transition.newLevel() == null || transition.newLevel() == player.serverLevel()) return;
        var destination = PositionMoveRotation.calculateAbsolute(PositionMoveRotation.of(player),
            PositionMoveRotation.of(transition), transition.relatives()).position();
        LandWait.before(transition.newLevel(), destination.x, destination.z);
    }
}
