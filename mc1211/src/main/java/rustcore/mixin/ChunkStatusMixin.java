package rustcore.mixin;

import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatusTask;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.Steps;

/**
 * 1.21: the work of a step moved from ChunkStatus.generate to ChunkStep.apply (ChunkStatusTask.doWork, called twice there: with and
 * without the chunk generation profiler). Only the work of the step moves. What mods have added to the method itself stays on the
 * thread of the original. (The file keeps its 1.20.1 name so the mixin configs and the C2ME check stay the same.)
 */
@Mixin(ChunkStep.class)
abstract class ChunkStatusMixin {
    @Redirect(method = "apply", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/status/ChunkStatusTask;doWork(Lnet/minecraft/world/level/chunk/status/WorldGenContext;Lnet/minecraft/world/level/chunk/status/ChunkStep;Lnet/minecraft/util/StaticCache2D;Lnet/minecraft/world/level/chunk/ChunkAccess;)Ljava/util/concurrent/CompletableFuture;"), require = 2)
    private CompletableFuture<ChunkAccess> rustcore$work(ChunkStatusTask task, WorldGenContext context, ChunkStep step, StaticCache2D<GenerationChunkHolder> cache, ChunkAccess chunk) {
        if (Steps.moves(step.targetStatus(), context.level(), context.generator(), chunk.getPos())) {
            CompletableFuture<ChunkAccess> moved = Steps.move(context.level(), chunk.getPos(), () -> task.doWork(context, step, cache, chunk));
            if (moved != null) return moved;
        }
        CompletableFuture<ChunkAccess> result = task.doWork(context, step, cache, chunk);
        Steps.finished(step.targetStatus(), context.generator());
        return result;
    }
}
