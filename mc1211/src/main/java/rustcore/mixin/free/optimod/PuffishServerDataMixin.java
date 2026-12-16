package rustcore.mixin.free.optimod;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.FreeEntity;
import rustcore.free.Threads;

/**
 * Pufferfish's Skills stores all players' skill data in a single overworld SavedData ("puffish_skills"), queried across all dimensions
 * during player/entity ticks. Backing ServerData.players with a ConcurrentHashMap and entering the target player's region on cross-region
 * access makes cache-hit reads safe without holding a global Gate.Lane across all regions and dimensions.
 */
@Pseudo
@Mixin(targets = "net.puffish.skillsmod.server.data.ServerData", remap = false)
abstract class PuffishServerDataMixin {
    @Shadow @Final @Mutable private Map<?, ?> players;

    @Inject(method = "<init>()V", at = @At("TAIL"), remap = false)
    private void rustcore$concurrentMap(CallbackInfo ci) {
        if (!(players instanceof ConcurrentHashMap)) {
            players = players == null ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(players);
        }
        Threads.puffishSkillsSafe = true;
    }

    @Inject(method = "getPlayerData", at = @At("HEAD"), remap = false)
    private void rustcore$getPlayerData(ServerPlayer player, CallbackInfoReturnable<?> cir) {
        if (player != null) Threads.touchOwner((FreeEntity) player);
    }

    @Inject(method = "putPlayerData", at = @At("HEAD"), remap = false)
    private void rustcore$putPlayerData(ServerPlayer player, @Coerce Object data, CallbackInfo ci) {
        if (player != null) Threads.touchOwner((FreeEntity) player);
    }
}
