package rustcore.mixin;

import com.mojang.datafixers.util.Either;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.Steps;

@Mixin(ChunkStatus.class)
abstract class ChunkStatusMixin {
    /** Only the work of the step moves. What mods have added to the method itself stays on the thread of the original. */
    @Redirect(method = "generate", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkStatus$GenerationTask;doWork(Lnet/minecraft/world/level/chunk/ChunkStatus;Ljava/util/concurrent/Executor;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;Lnet/minecraft/server/level/ThreadedLevelLightEngine;Ljava/util/function/Function;Ljava/util/List;Lnet/minecraft/world/level/chunk/ChunkAccess;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> rustcore$work(ChunkStatus.GenerationTask task, ChunkStatus step, Executor executor, ServerLevel level, ChunkGenerator generator,
            StructureTemplateManager templates, ThreadedLevelLightEngine light, Function<ChunkAccess, CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>> full, List<ChunkAccess> chunks, ChunkAccess chunk) {
        if (Steps.moves(step, level, generator, chunk.getPos())) {
            CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> moved = Steps.move(level, chunk.getPos(), () -> task.doWork(step, executor, level, generator, templates, light, full, chunks, chunk));
            if (moved != null) return moved;
        }
        CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> result = task.doWork(step, executor, level, generator, templates, light, full, chunks, chunk);
        Steps.finished(step, generator);
        return result;
    }
}
