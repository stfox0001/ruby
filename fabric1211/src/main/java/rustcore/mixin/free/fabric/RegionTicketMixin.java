package rustcore.mixin.free.fabric;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/** Part 1e: ticket changes from region threads run later on the Server thread. */
@Mixin(ServerChunkCache.class)
abstract class RegionTicketMixin {
    @Inject(method = "addTicketAndLoadWithRadius", at = @At("HEAD"), cancellable = true)
    private void rustcore$load(TicketType type, ChunkPos pos, int radius,
            CallbackInfoReturnable<java.util.concurrent.CompletableFuture<?>> cir) {
        if (Threads.onRegionThread()) cir.setReturnValue(Threads.loadTicket((ServerChunkCache) (Object) this, type, pos, radius));
    }

    @Inject(method = "addTicket(Lnet/minecraft/server/level/Ticket;Lnet/minecraft/world/level/ChunkPos;)V", at = @At("HEAD"), cancellable = true)
    private void rustcore$addTicketObj(Ticket ticket, ChunkPos pos, CallbackInfo ci) {
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        if (Threads.ticketLater(self, pos, () -> self.addTicket(ticket, pos))) ci.cancel();
    }

    @Inject(method = "addTicketWithRadius(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)V", at = @At("HEAD"), cancellable = true)
    private void rustcore$addTicket(TicketType type, ChunkPos pos, int distance, CallbackInfo ci) {
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        if (Threads.ticketLater(self, pos, () -> self.addTicketWithRadius(type, pos, distance))) ci.cancel();
    }

    @Inject(method = "removeTicketWithRadius(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)V", at = @At("HEAD"), cancellable = true)
    private void rustcore$removeTicket(TicketType type, ChunkPos pos, int distance, CallbackInfo ci) {
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        if (Threads.ticketLater(self, pos, () -> self.removeTicketWithRadius(type, pos, distance))) ci.cancel();
    }

    /** ServerLevel.setChunkForced (/forceload, chunk-loader mods) reaches TicketStorage here, not through the region ticket methods. */
    @Inject(method = "updateChunkForced(Lnet/minecraft/world/level/ChunkPos;Z)Z", at = @At("HEAD"), cancellable = true)
    private void rustcore$forced(ChunkPos pos, boolean add, CallbackInfoReturnable<Boolean> ci) {
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        if (Threads.onRegionThread()) ci.setReturnValue(Threads.forceChunk(self, pos, add));
    }
}
