package rustcore.mixin.free;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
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

    // The body of protoChunkToFullChunk: see ChunkFullStepMixin (no @Redirect there, ModernFix redirects the same call).

    /** prepareTickingChunk: postProcessGeneration and startTickingChunk. */
    @Redirect(method = "prepareTickingChunk", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Object> rustcore$tickingStep(CompletableFuture<Object> f, Function<Object, Object> body, Executor ex, ChunkHolder holder) {
        return f.thenApplyAsync(body, Global.wrap(level, holder.getPos(), ex));
    }

    // 1.20.2 no longer builds chunk packets here: onChunkReadyToSend and applyChunkTrackingView only mark the chunk pending in each
    // player's PlayerChunkSender, and the packet is built in sendNextChunks at the end of MinecraftServer.tickChildren, inside the window
    // with all regions held. The pending set is made safe by PlayerChunkSenderMixin.

    /** The whole body of scheduleUnload, so remove, save and unload stay one piece. */
    @Redirect(method = "scheduleUnload", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenAcceptAsync(Ljava/util/function/Consumer;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> rustcore$unloadStep(CompletableFuture<Object> f, Consumer<Object> body, Executor ex, long pos, ChunkHolder holder) {
        return f.thenAcceptAsync(body, Global.wrap(level, holder.getPos(), ex));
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
    private void rustcore$scanBegin(ChunkHolder holder, CallbackInfoReturnable<Boolean> cir) {
        rustcore$scan = true;
    }

    @Inject(method = "saveChunkIfNeeded", at = @At("RETURN"))
    private void rustcore$scanEnd(ChunkHolder holder, CallbackInfoReturnable<Boolean> cir) {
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
