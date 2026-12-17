package rustcore.mixin.free;

import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.server.network.PlayerChunkSender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Global;

/**
 * Part 1e, 1.20.2 chunk sending (replaces 1.20.1's PlayerLoadedChunkMixin, whose entity walk in ChunkMap.playerLoadedChunk no longer
 * exists). A player's PlayerChunkSender keeps the chunks still to send in a LongOpenHashSet, and in free mode several threads change
 * and read it at once: the player's region thread through ChunkMap.move / updateChunkTracking (markChunkPendingToSend, dropChunk), the
 * Server thread's chunk steps through prepareTickingChunk / onChunkReadyToSend for chunks of other regions, and region threads that
 * update tracked entities (ChunkMap.isChunkTracked asks isPending). The set becomes a synchronized view of the same set: same content,
 * same order. Its only walk (collectChunksToSend, from sendNextChunks at the end of MinecraftServer.tickChildren) runs in the window
 * with all regions held. Without the region threads of part 1e (Global.THREADS false) the original set stays.
 */
@Mixin(PlayerChunkSender.class)
abstract class PlayerChunkSenderMixin {
    @Shadow
    @Final
    @Mutable
    private LongSet pendingChunks;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void rustcore$safePending(boolean memoryConnection, CallbackInfo ci) {
        if (Global.THREADS) pendingChunks = LongSets.synchronize(pendingChunks);
    }
}
