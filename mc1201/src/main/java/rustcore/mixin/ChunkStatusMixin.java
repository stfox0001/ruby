package rustcore.mixin;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ToFullChunk;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.Steps;

@Mixin(ChunkStatus.class)
abstract class ChunkStatusMixin {
    /** Leave the caller's status update and profiling on the original chain. */
    @Redirect(method = "generate", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/status/ChunkStatus$GenerationTask;doWork(Lnet/minecraft/world/level/chunk/status/WorldGenContext;Lnet/minecraft/world/level/chunk/status/ChunkStatus;Ljava/util/concurrent/Executor;Lnet/minecraft/world/level/chunk/status/ToFullChunk;Ljava/util/List;Lnet/minecraft/world/level/chunk/ChunkAccess;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<ChunkAccess> rustcore$work(ChunkStatus.GenerationTask task, WorldGenContext context, ChunkStatus step, Executor executor,
            ToFullChunk full, List<ChunkAccess> chunks, ChunkAccess chunk) {
        if (Steps.moves(step, context.level(), context.generator(), chunk.getPos())) {
            CompletableFuture<ChunkAccess> moved = Steps.move(context.level(), chunk.getPos(), () -> task.doWork(context, step, executor, full, chunks, chunk));
            if (moved != null) return moved;
        }
        CompletableFuture<ChunkAccess> result = task.doWork(context, step, executor, full, chunks, chunk);
        Steps.finished(step, context.generator());
        return result;
    }
}
