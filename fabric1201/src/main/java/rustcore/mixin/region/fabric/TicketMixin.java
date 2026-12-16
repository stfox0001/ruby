package rustcore.mixin.region.fabric;

import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Fabric: the vanilla tickets. Forge sends them to its own ones with forceTicks (region.forge.TicketMixin). */
@Mixin(value = ServerChunkCache.class, priority = 500)
abstract class TicketMixin {
    @Inject(method = {"addRegionTicket(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;)V", "removeRegionTicket(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;)V"},
        at = @At("HEAD"))
    private void rustcore$ticket(CallbackInfo ci) {
        Phase.hold(Why.TICKET);
    }
}
