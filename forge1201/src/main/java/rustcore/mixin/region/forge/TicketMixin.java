package rustcore.mixin.region.forge;

import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Forge only: the tickets with forceTicks are Forge's, and the vanilla ones call them. Same priority as region.ChunkCacheMixin, where it was. */
@Mixin(value = ServerChunkCache.class, priority = 500)
abstract class TicketMixin {
    @Inject(method = {"addRegionTicket(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;Z)V", "removeRegionTicket(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;Z)V"},
        at = @At("HEAD"), remap = false)
    private void rustcore$ticket(CallbackInfo ci) {
        Phase.hold(Why.TICKET);
    }
}
