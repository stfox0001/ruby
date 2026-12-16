package rustcore.mixin.region;

import com.mojang.datafixers.util.Either;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Region;
import rustcore.region.Why;

/**
 * The original lets every other thread wait for the server thread, which waits for the workers. Comes before the mixins of mods,
 * which do the same. hasChunk needs nothing: it only reads what stands still.
 */
@Mixin(value = ServerChunkCache.class, priority = 500)
abstract class ChunkCacheMixin {
    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;", at = @At("HEAD"), cancellable = true)
    private void rustcore$chunk(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        Region r = Phase.region();
        // Free regions with cells: the free hook (RegionChunkMixin) reads chunks for pool threads; a load stops the other cells there.
        if (r == null || Thread.currentThread() instanceof rustcore.region.FreeCells.Worker) return;
        if (r.observed()) r.reads((ServerChunkCache) (Object) this, x, z, load);
        else if (!r.exclusive()) cir.setReturnValue(r.chunk((ServerChunkCache) (Object) this, x, z, status, load));
    }

    @Inject(method = "getChunkNow", at = @At("HEAD"), cancellable = true)
    private void rustcore$chunkNow(int x, int z, CallbackInfoReturnable<LevelChunk> cir) {
        Region r = Phase.region();
        // Free regions with cells: the free hook (RegionChunkMixin) reads chunks for pool threads; a load stops the other cells there.
        if (r == null || Thread.currentThread() instanceof rustcore.region.FreeCells.Worker) return;
        if (r.observed()) r.reads((ServerChunkCache) (Object) this, x, z, false);
        else if (!r.exclusive()) cir.setReturnValue(r.chunkNow((ServerChunkCache) (Object) this, x, z));
    }

    @Inject(method = "getChunkFuture", at = @At("HEAD"))
    private void rustcore$chunkFuture(CallbackInfoReturnable<CompletableFuture<net.minecraft.server.level.ChunkResult<ChunkAccess>>> cir) {
        Phase.holdAll(Why.LOAD);
    }

    /** Chunks have come or gone, so the workers must look again too. */
    @Inject(method = "clearCache", at = @At("HEAD"))
    private void rustcore$changed(CallbackInfo ci) {
        Phase.chunksChanged();
    }
}
