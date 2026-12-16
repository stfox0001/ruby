package rustcore.mixin.free.fabric;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/** Part 1e: ticket changes from region threads run later on the Server thread. Fabric: the vanilla methods. */
@Mixin(ServerChunkCache.class)
abstract class RegionTicketMixin {
    @Inject(method = "addRegionTicket(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;)V", at = @At("HEAD"), cancellable = true)
    private <T> void rustcore$addTicket(TicketType<T> type, ChunkPos pos, int distance, T value, CallbackInfo ci) {
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        if (Threads.ticketLater(self, pos, () -> self.addRegionTicket(type, pos, distance, value))) ci.cancel();
    }

    @Inject(method = "removeRegionTicket(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;)V", at = @At("HEAD"), cancellable = true)
    private <T> void rustcore$removeTicket(TicketType<T> type, ChunkPos pos, int distance, T value, CallbackInfo ci) {
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        if (Threads.ticketLater(self, pos, () -> self.removeRegionTicket(type, pos, distance, value))) ci.cancel();
    }

    /** ServerLevel.setChunkForced (/forceload, chunk-loader mods) reaches DistanceManager here, not through the region ticket methods. */
    @Inject(method = "updateChunkForced(Lnet/minecraft/world/level/ChunkPos;Z)V", at = @At("HEAD"), cancellable = true)
    private void rustcore$forced(ChunkPos pos, boolean add, CallbackInfo ci) {
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        if (Threads.ticketLater(self, pos, () -> self.updateChunkForced(pos, add))) ci.cancel();
    }
}
