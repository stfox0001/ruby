package rustcore.mixin.region.fabric;

import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Hold the phase while changing world tickets. */
@Mixin(value = ServerChunkCache.class, priority = 500)
abstract class TicketMixin {
    @Inject(method = {"addTicket(Lnet/minecraft/server/level/Ticket;Lnet/minecraft/world/level/ChunkPos;)V",
        "addTicketWithRadius(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)V",
        "removeTicketWithRadius(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)V"}, at = @At("HEAD"))
    private void rustcore$ticket(CallbackInfo ci) {
        Phase.hold(Why.TICKET);
    }
    @Inject(method = "addTicketAndLoadWithRadius", at = @At("HEAD"))
    private void rustcore$load(org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<java.util.concurrent.CompletableFuture<?>> cir) {
        Phase.hold(Why.TICKET);
    }

    @Inject(method = "updateChunkForced(Lnet/minecraft/world/level/ChunkPos;Z)Z", at = @At("HEAD"))
    private void rustcore$forced(org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> ci) {
        Phase.hold(Why.TICKET);
    }
}
