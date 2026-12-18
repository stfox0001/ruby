package rustcore.mixin.free;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.FreeLevel;
import rustcore.free.Global;
import rustcore.free.RegionThread;
import rustcore.free.Threads;

/** Coordinates ServerChunkCache access on region threads (returning loaded chunks or lending the region
 * while loading) and routes light updates as chunk steps; other threads keep vanilla behaviour. */
@Mixin(ServerChunkCache.class)
abstract class RegionChunkMixin {
    @Shadow
    @Final
    ServerLevel level;

    @Shadow
    @Final
    public net.minecraft.server.level.ChunkMap chunkMap;

    @Shadow private long lastInhabitedUpdate;
    @Shadow private void tickChunks() { throw new AssertionError(); }

    @Redirect(method = "tick(Ljava/util/function/BooleanSupplier;Z)V", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/level/DistanceManager;purgeStaleTickets()V"), require = 1)
    private void rustcore$purge(net.minecraft.server.level.DistanceManager manager) {
        FreeLevel fl = FreeLevel.of(level);
        if (fl == null || !fl.skipDeferredPurge()) ((DistanceAccess) manager).rustcore$purgeStaleTickets();
    }

    // Keep purge and distance updates before the pass, unload and clearCache after it.
    // Redirect the caller: ServerCore can replace the list and suppress shuffle inside tickChunks.
    @Redirect(method = "tick(Ljava/util/function/BooleanSupplier;Z)V", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/level/ServerChunkCache;tickChunks()V"))
    private void rustcore$levelChunks(ServerChunkCache cache) {
        FreeLevel fl = FreeLevel.of(level);
        if (fl == null || !fl.synchronizedTicks()) {
            tickChunks();
            return;
        }
        long time = level.getGameTime();
        long elapsed = time - lastInhabitedUpdate;
        lastInhabitedUpdate = time;
        fl.tickChunks(elapsed);
    }

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;", at = @At("HEAD"), cancellable = true)
    private void rustcore$regionChunk(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        if (Thread.currentThread() instanceof RegionThread) {
            cir.setReturnValue(Threads.chunk((ServerChunkCache) (Object) this, x, z, status, load));
        } else {
            rustcore.free.ChunkWait.beginLookup((ServerChunkCache) (Object) this, x, z, status, load);
        }
    }

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;", at = @At("RETURN"))
    private void rustcore$endLookup(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        rustcore.free.ChunkWait.endLookup((ServerChunkCache) (Object) this, x, z, status, load);
    }

    @Inject(method = "getChunkNow", at = @At("HEAD"), cancellable = true)
    private void rustcore$regionChunkNow(int x, int z, CallbackInfoReturnable<LevelChunk> cir) {
        if (Thread.currentThread() instanceof RegionThread) cir.setReturnValue(Threads.chunkNow((ServerChunkCache) (Object) this, x, z));
    }

    /** Wraps onLightUpdate via Global.wrap whenever free mode may still start, so updates queued
     * before a late install still synchronize against region threads. */
    @Inject(method = "onLightUpdate", at = @At("HEAD"), cancellable = true)
    private void rustcore$lightStep(LightLayer layer, SectionPos pos, CallbackInfo ci) {
        if (!Global.THREADS || !Global.mayStart()) return;
        ChunkPos c = pos.chunk();
        ChunkMapAccess map = (ChunkMapAccess) chunkMap;
        Global.wrap(level, c, map.rustcore$mainExecutor()).execute(() -> {
            ChunkHolder h = map.rustcore$visible(c.toLong());
            if (h != null) h.sectionLightChanged(layer, pos.y());
        });
        ci.cancel();
    }
}
