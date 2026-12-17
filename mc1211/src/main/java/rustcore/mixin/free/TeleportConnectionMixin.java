package rustcore.mixin.free;

import net.minecraft.world.entity.PositionMoveRotation;

import java.util.Set;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Relative;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.LandWait;

/** Teleports inside a level wait for their land before they begin (LandWait). */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class TeleportConnectionMixin {
    @Shadow public ServerPlayer player;

    @Inject(method = "teleport(Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V", at = @At("HEAD"))
    private void rustcore$land(PositionMoveRotation move, Set<Relative> relative, CallbackInfo ci) {
        var destination = PositionMoveRotation.calculateAbsolute(PositionMoveRotation.of(player), move, relative).position();
        LandWait.before(player.serverLevel(), destination.x, destination.z);
    }
}
