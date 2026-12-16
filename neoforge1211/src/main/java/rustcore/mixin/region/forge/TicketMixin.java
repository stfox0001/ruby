package rustcore.mixin.region.forge;

import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** NeoForge only (as Forge 1.20.1): the tickets with forceTicks are NeoForge's, and the vanilla 4-argument ones call them. Same priority as region.ChunkCacheMixin, where it was. */
@Mixin(value = ServerChunkCache.class, priority = 500)
abstract class TicketMixin {
    @Inject(method = {"addRegionTicket(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;Z)V", "removeRegionTicket(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;Z)V"},
        at = @At("HEAD"), remap = false)
    private void rustcore$ticket(CallbackInfo ci) {
        Phase.hold(Why.TICKET);
    }
}
