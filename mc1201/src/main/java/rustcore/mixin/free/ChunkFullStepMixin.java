package rustcore.mixin.free;

import java.util.concurrent.Executor;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;

/**
 * Part 1d, the body of protoChunkToFullChunk (LevelChunk made, setLoaded(true), block entities, tick containers, ChunkEvent.Load)
 * becomes a step of its owner region: the executor of its thenApplyAsync is wrapped. A @ModifyArg, not a @Redirect, applied before the
 * default priority: ModernFix (bugfix.chunk_deadlock.ChunkMapLoadMixin) redirects the same call to its createSurrogateFuture, and two
 * redirects on one call fail (COL1). With ModernFix see Global.wrapCarrying. Without ModernFix this is exactly
 * f.thenApplyAsync(body, Global.wrap(level, pos, ex)).
 */
@Mixin(value = ChunkMap.class, priority = 900)
abstract class ChunkFullStepMixin {
    @Shadow
    @Final
    ServerLevel level;

    @Shadow
    @Final
    private net.minecraft.util.thread.BlockableEventLoop<Runnable> mainThreadExecutor;

    @Unique
    private static final ThreadLocal<ChunkHolder> rustcore$fullHolder = new ThreadLocal<>();

    @Inject(method = "protoChunkToFullChunk", at = @At("HEAD"))
    private void rustcore$fullHead(ChunkHolder holder, CallbackInfoReturnable<?> cir) {
        rustcore$fullHolder.set(holder);
    }

    @ModifyArg(method = "protoChunkToFullChunk", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"), index = 1)
    private Executor rustcore$fullStep(Executor ex) {
        ChunkHolder holder = rustcore$fullHolder.get();
        rustcore$fullHolder.remove();
        return holder == null ? ex : Global.wrapCarrying(level, holder.getPos(), ex, mainThreadExecutor);
    }
}
