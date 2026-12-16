package rustcore.mixin.free;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;

/**
 * Part 1d, the body of the FULL step (LevelChunk made, setFullStatus, runPostLoad, setLoaded(true), block entities, tick containers)
 * becomes a step of its owner region: the executor that runs it is wrapped. In 1.20.1 this body was ChunkMap.protoChunkToFullChunk and
 * its thenApplyAsync; in 1.21.1 it is the static ChunkStatusTasks.full, which runs it with
 * CompletableFuture.supplyAsync(body, runnable -> mainThreadMailBox.tell(...)). The executor argument of that call (index 1) is wrapped
 * as before, with the level from the WorldGenContext and the position of the chunk. A @ModifyArg, not a @Redirect, applied before the
 * default priority, so that a mod redirecting the same call still applies (ModernFix's bugfix.chunk_deadlock redirected the 1.20.1 call,
 * COL1). Global.wrapCarrying keeps that case: it only carries when ModernFix's createSurrogateFuture is merged into ChunkMap, otherwise
 * it is exactly Global.wrap(level, pos, ex).
 */
@Mixin(value = ChunkStatusTasks.class, priority = 900)
abstract class ChunkFullStepMixin {
    /**
     * The level and position of the full call that runs now on this thread, set at its head and taken at its supplyAsync (an Object[]:
     * a class of its own in the mixin package could not be loaded).
     */
    @Unique
    private static final ThreadLocal<Object[]> rustcore$full = new ThreadLocal<>();

    @Inject(method = "full", at = @At("HEAD"))
    private static void rustcore$fullHead(WorldGenContext context, ChunkStep step, StaticCache2D<?> cache, ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        rustcore$full.set(new Object[] {context.level(), chunk.getPos()});
    }

    @ModifyArg(method = "full", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"), index = 1)
    private static Executor rustcore$fullStep(Executor ex) {
        Object[] full = rustcore$full.get();
        rustcore$full.remove();
        if (full == null) return ex;
        ServerLevel level = (ServerLevel) full[0];
        Executor main = ((ChunkMapAccess) level.getChunkSource().chunkMap).rustcore$mainExecutor();
        return Global.wrapCarrying(level, (ChunkPos) full[1], ex, main);
    }
}
