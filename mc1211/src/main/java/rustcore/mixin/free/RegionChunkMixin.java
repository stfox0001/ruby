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

/**
 * Part 1e (plan sections 4 and 10, hooks of ServerChunkCache). On a region thread, a chunk that is there comes from its holder; a missing
 * one is loaded by the original route while the region is lent to its chunk steps. Ticket changes from region threads run on the Server
 * thread through the chunk executor's queue (free.forge/free.fabric RegionTicketMixin). A light change reaches its holder as a chunk step. On other threads nothing changes.
 */
@Mixin(ServerChunkCache.class)
abstract class RegionChunkMixin {
    @Shadow
    @Final
    ServerLevel level;

    @Shadow
    @Final
    public net.minecraft.server.level.ChunkMap chunkMap;

    // Block updates and delayed light steps can enqueue different regions at once.
    @Shadow @Final @org.spongepowered.asm.mixin.Mutable
    private java.util.Set<ChunkHolder> chunkHoldersToBroadcast;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void rustcore$broadcastSet(CallbackInfo ci) {
        chunkHoldersToBroadcast = java.util.Collections.synchronizedSet(chunkHoldersToBroadcast);
    }

    @Shadow private long lastInhabitedUpdate;
    @Shadow private void tickChunks() { throw new AssertionError(); }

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
        if (Thread.currentThread() instanceof RegionThread) cir.setReturnValue(Threads.chunk((ServerChunkCache) (Object) this, x, z, status, load));
    }

    @Inject(method = "getChunkNow", at = @At("HEAD"), cancellable = true)
    private void rustcore$regionChunkNow(int x, int z, CallbackInfoReturnable<LevelChunk> cir) {
        if (Thread.currentThread() instanceof RegionThread) cir.setReturnValue(Threads.chunkNow((ServerChunkCache) (Object) this, x, z));
    }

    /**
     * The light filters of a holder belong to the region of its chunk (plan section 4: onLightUpdate is a step). Decided when the task
     * runs, not when it is queued (Global.wrap): the light worker queues these all the time, so with a late install some are always queued
     * before it and run after it, while region threads read and clear the holder's light sets. So this takes the original's place whenever
     * part 1e may still start in this run; until free regions run, Global.wrap runs the same body as the original task (one lambda more).
     * Once the verdict refused them (Global.mayStart false), the original runs.
     */
    @Inject(method = "onLightUpdate", at = @At("HEAD"), cancellable = true)
    private void rustcore$lightStep(LightLayer layer, SectionPos pos, CallbackInfo ci) {
        if (!Global.THREADS || !Global.mayStart()) return;
        ChunkPos c = pos.chunk();
        ChunkMapAccess map = (ChunkMapAccess) chunkMap;
        Global.wrap(level, c, map.rustcore$mainExecutor()).execute(() -> {
            ChunkHolder h = map.rustcore$visible(c.toLong());
            if (h != null && h.sectionLightChanged(layer, pos.y())) chunkHoldersToBroadcast.add(h);
        });
        ci.cancel();
    }
}
