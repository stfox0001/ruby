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
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;

/** Routes chunk lifecycle steps that touch land through the owning region (no-op unless window mode is on).
 * Async continuations get wrapped executors; synchronous hooks run as steps or queue themselves. */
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

    // The body of the FULL step (1.20.1 protoChunkToFullChunk, 1.21.1 the static ChunkStatusTasks.full): see ChunkFullStepMixin.

    @org.spongepowered.asm.mixin.Unique
    private static final ThreadLocal<ChunkHolder> rustcore$accessibleHolder = new ThreadLocal<>();

    @Inject(method = "prepareAccessibleChunk", at = @At("HEAD"), require = 0)
    private void rustcore$accessibleBegin(ChunkHolder holder, CallbackInfoReturnable<?> cir) {
        if (rustcore.free.ChunkWait.enabled()) rustcore$accessibleHolder.set(holder);
    }

    // Keep prepareAccessibleChunk's completion (and C2ME inline continuations) under the chunk's owner.
    @ModifyArg(method = "prepareAccessibleChunk", at = @At(value = "INVOKE",
        target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"),
        index = 1, require = 0)
    private Executor rustcore$accessibleExecutor(Executor ex) {
        ChunkHolder holder = rustcore$accessibleHolder.get();
        rustcore$accessibleHolder.remove();
        return holder == null ? ex : Global.wrapChunkWaitAccessible(level, holder.getPos(), ex);
    }

    @Inject(method = "prepareAccessibleChunk", at = @At("RETURN"), require = 0)
    private void rustcore$accessibleEnd(ChunkHolder holder, CallbackInfoReturnable<?> cir) {
        if (rustcore.free.ChunkWait.enabled()) rustcore$accessibleHolder.remove();
    }

    /**
     * prepareTickingChunk: both thenApplyAsync calls, as in 1.20.1 (the list-to-chunk map on the main thread mailbox, then
     * postProcessGeneration and startTickingChunk on the main thread executor). In 1.21.1 the second body also marks the chunk pending
     * to send for the players that see it (onChunkReadyToSend), or hands that to the main thread executor once the holder's send sync
     * future completes.
     */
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

    @Inject(method = "onFullChunkStatusChange", at = @At("HEAD"), cancellable = true)
    private void rustcore$statusStep(ChunkPos pos, FullChunkStatus status, CallbackInfo ci) {
        if (Global.asStep(level, pos.x, pos.z, () -> onFullChunkStatusChange(pos, status))) ci.cancel();
    }

    /** True while saveChunkIfNeeded (the save scan of processUnloads) runs; Server thread only. */
    @org.spongepowered.asm.mixin.Unique
    private boolean rustcore$scan;

    @Inject(method = "saveChunkIfNeeded", at = @At("HEAD"))
    private void rustcore$scanBegin(ChunkHolder holder, CallbackInfoReturnable<Boolean> cir) {
        rustcore$scan = true;
    }

    @Inject(method = "saveChunkIfNeeded", at = @At("RETURN"))
    private void rustcore$scanEnd(ChunkHolder holder, CallbackInfoReturnable<Boolean> cir) {
        rustcore$scan = false;
    }

    /** Runs or queues chunk saves under the owner region, returning the expected scan result for saveChunkIfNeeded. */
    @Inject(method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z", at = @At("HEAD"), cancellable = true)
    private void rustcore$saveStep(ChunkAccess chunk, CallbackInfoReturnable<Boolean> cir) {
        boolean scan = rustcore$scan;
        rustcore$scan = false;
        Boolean done = Global.saveStep(level, chunk, () -> save(chunk), scan);
        if (done != null) cir.setReturnValue(done);
    }
}
