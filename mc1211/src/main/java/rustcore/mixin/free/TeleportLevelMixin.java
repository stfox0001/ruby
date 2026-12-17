package rustcore.mixin.free;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.LandWait;

/** The same for teleports into another level. */
@Mixin(ServerPlayer.class)
abstract class TeleportLevelMixin {
    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDFF)V", at = @At("HEAD"))
    private void rustcore$land(ServerLevel level, double x, double y, double z, float yaw, float pitch, CallbackInfo ci) {
        LandWait.before(level, x, z);
    }
}
