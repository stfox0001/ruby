package rustcore.mixin.free;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;

/**
 * Part 1d, chunk steps (plan section 4): chunk work that touches land enters the owner region of its section. The async bodies get a
 * wrapped executor, so the Runnable that completes them becomes a step; the synchronous ones run as a step or queue themselves.
 * Everything here does nothing unless mode window is on (Global.wrap and Global.asStep return the original then).
 */
@Mixin(ChunkMap.class)
abstract class ChunkStepsMixin {
    @Shadow
    @Final
    ServerLevel level;

    @Shadow
    void onFullChunkStatusChange(ChunkPos pos, FullChunkStatus status) {
        throw new AssertionError();
    }

    @Shadow
    private boolean save(ChunkAccess chunk) {
        throw new AssertionError();
    }

    // The eager-save set and its iterator belong to the server. A new dirty edge must not
    // race the scan's remove(), even while that scan is waiting for a region step.
    @Shadow @Final private it.unimi.dsi.fastutil.longs.LongSet chunksToEagerlySave;
    @org.spongepowered.asm.mixin.Unique
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> rustcore$dirty = new java.util.concurrent.ConcurrentLinkedQueue<>();

    @Inject(method = "setChunkUnsaved", at = @At("HEAD"), cancellable = true)
    private void rustcore$enqueueDirty(ChunkPos pos, CallbackInfo ci) {
        if (Thread.currentThread() == level.getServer().getRunningThread()) return;
        rustcore$dirty.add(pos.toLong());
        ci.cancel();
    }

    @Inject(method = "saveChunksEagerly", at = @At("HEAD"))
    private void rustcore$drainDirty(CallbackInfo ci) {
        for (Long pos; (pos = rustcore$dirty.poll()) != null; ) chunksToEagerlySave.add(pos.longValue());
    }

    // The body of the FULL step (1.20.1 protoChunkToFullChunk, 1.21.1 the static ChunkStatusTasks.full): see ChunkFullStepMixin.

    /** Post-processing and startTickingChunk now share one continuation. */
    @Redirect(method = "prepareTickingChunk", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Object> rustcore$tickingStep(CompletableFuture<Object> f, Function<Object, Object> body, Executor ex, ChunkHolder holder) {
        return f.thenApplyAsync(body, Global.wrap(level, holder.getPos(), ex));
    }

    // 1.20.1's sending part (a thenAcceptAsync in prepareTickingChunk whose body built the chunk packet from the block entity map and
    // updated the tracked entities of the chunk, so it ran as a step of the chunk's owner; and the HEAD hook on playerLoadedChunk) has no
    // counterpart in 1.21.1: onChunkReadyToSend and applyChunkTrackingView only mark the chunk pending in each player's PlayerChunkSender,
    // and the packet is built in PlayerChunkSender.sendNextChunks at the end of MinecraftServer.tickChildren, which runs inside the window
    // with all regions held. Nothing of the land is read there any more; the per-player pending set, which region threads and steps
    // change at once, is made safe by PlayerChunkSenderMixin.

    /** The whole body of scheduleUnload, so remove, save and unload stay one piece (1.21.1: thenRunAsync on the save sync future). */
    @Redirect(method = "scheduleUnload", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenRunAsync(Ljava/lang/Runnable;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> rustcore$unloadStep(CompletableFuture<?> f, Runnable body, Executor ex, long pos, ChunkHolder holder) {
        return f.thenRunAsync(body, Global.wrap(level, holder.getPos(), ex));
    }

    /** Status changes, up and down (down is called synchronously inside the ticket update; it never waits there). */
    @Inject(method = "onFullChunkStatusChange", at = @At("HEAD"), cancellable = true)
    private void rustcore$statusStep(ChunkPos pos, FullChunkStatus status, CallbackInfo ci) {
        if (Global.asStep(level, pos.x, pos.z, () -> onFullChunkStatusChange(pos, status))) ci.cancel();
    }

    /** True while saveChunkIfNeeded (the save scan of processUnloads) runs; Server thread only. */
    @org.spongepowered.asm.mixin.Unique
    private boolean rustcore$scan;

    @Inject(method = "saveChunkIfNeeded", at = @At("HEAD"))
    private void rustcore$scanBegin(ChunkHolder holder, long now, CallbackInfoReturnable<Boolean> cir) {
        rustcore$scan = true;
    }

    @Inject(method = "saveChunkIfNeeded", at = @At("RETURN"))
    private void rustcore$scanEnd(ChunkHolder holder, long now, CallbackInfoReturnable<Boolean> cir) {
        rustcore$scan = false;
    }

    /**
     * Guard at the bottom: a save on a region the Server thread did not enter runs as a step, or queues itself. A queued save answers what
     * the original save of that chunk answers to the save scan (true for a full chunk), so saveChunkIfNeeded counts it and puts the chunk's
     * 10 s cooldown as the original does; other callers get false.
     */
    @Inject(method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z", at = @At("HEAD"), cancellable = true)
    private void rustcore$saveStep(ChunkAccess chunk, CallbackInfoReturnable<Boolean> cir) {
        boolean scan = rustcore$scan;
        rustcore$scan = false;
        Boolean done = Global.saveStep(level, chunk, () -> save(chunk), scan);
        if (done != null) cir.setReturnValue(done);
    }
}
