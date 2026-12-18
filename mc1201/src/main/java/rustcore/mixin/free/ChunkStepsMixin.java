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

    @org.spongepowered.asm.mixin.Unique
    private static final ThreadLocal<ChunkHolder> rustcore$accessibleHolder = new ThreadLocal<>();

    @Inject(method = "prepareAccessibleChunk", at = @At("HEAD"), require = 0)
    private void rustcore$accessibleBegin(ChunkHolder holder, CallbackInfoReturnable<?> cir) {
        if (rustcore.free.ChunkWait.ON) rustcore$accessibleHolder.set(holder);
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
        if (rustcore.free.ChunkWait.ON) rustcore$accessibleHolder.remove();
    }

    @Redirect(method = "prepareTickingChunk", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Object> rustcore$tickingStep(CompletableFuture<Object> f, Function<Object, Object> body, Executor ex, ChunkHolder holder) {
        return f.thenApplyAsync(body, Global.wrap(level, holder.getPos(), ex));
    }

    @Redirect(method = "prepareTickingChunk", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenAcceptAsync(Ljava/util/function/Consumer;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> rustcore$sendStep(CompletableFuture<Object> f, Consumer<Object> body, Executor ex, ChunkHolder holder) {
        return f.thenAcceptAsync(body, Global.wrap(level, holder.getPos(), ex));
    }

    @Redirect(method = "scheduleUnload", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenAcceptAsync(Ljava/util/function/Consumer;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> rustcore$unloadStep(CompletableFuture<Object> f, Consumer<Object> body, Executor ex, long pos, ChunkHolder holder) {
        return f.thenAcceptAsync(body, Global.wrap(level, holder.getPos(), ex));
    }

    @Inject(method = "onFullChunkStatusChange", at = @At("HEAD"), cancellable = true)
    private void rustcore$statusStep(ChunkPos pos, FullChunkStatus status, CallbackInfo ci) {
        if (Global.asStep(level, pos.x, pos.z, () -> onFullChunkStatusChange(pos, status))) ci.cancel();
    }

    @Shadow
    private void playerLoadedChunk(net.minecraft.server.level.ServerPlayer player,
            org.apache.commons.lang3.mutable.MutableObject<net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket> packet,
            net.minecraft.world.level.chunk.LevelChunk chunk) {
        throw new AssertionError();
    }

    /** Runs playerLoadedChunk under the chunk's owner region (touch on region thread, step on Server thread)
     * to prevent concurrent mutation of the chunk's block entity map and tracked entities. */
    @Inject(method = "playerLoadedChunk", at = @At("HEAD"), cancellable = true)
    private void rustcore$sendAsOwner(net.minecraft.server.level.ServerPlayer player,
            org.apache.commons.lang3.mutable.MutableObject<net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket> packet,
            net.minecraft.world.level.chunk.LevelChunk chunk, CallbackInfo ci) {
        ChunkPos pos = chunk.getPos();
        if (rustcore.free.Threads.onRegionThread()) {
            rustcore.free.Threads.touch(level, pos.getMinBlockX(), pos.getMinBlockZ());
            return;
        }
        if (Global.asStep(level, pos.x, pos.z, () -> playerLoadedChunk(player, packet, chunk))) ci.cancel();
    }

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
