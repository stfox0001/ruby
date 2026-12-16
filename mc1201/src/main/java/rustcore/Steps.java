package rustcore;

import com.mojang.datafixers.util.Either;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.Util;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;

/**
 * The original makes surfaces and caves of one chunk at a time, on the same thread as trees and ores. Its own code only
 * writes to the chunk itself there and only reads finished steps around it, so these steps can run on all workers.
 * Where a mod has put code into such a step that shares something between chunks, that step stays as it was.
 */
public final class Steps {
    private static final Map<ChunkGenerator, Plan> PLANS = Collections.synchronizedMap(new WeakHashMap<>());
    private static volatile boolean on;
    /**
     * Steps that left the thread of the original and have not finished. The original works one chunk at a time, nearest to the
     * players first, and drops chunks that nobody needs any more while they wait (ChunkTaskPriorityQueueSorter). Moved steps
     * leave that queue, so only as many as the workers can run move at once; the others run where the original runs them,
     * which holds the queue back as the original does (T4: without this, unfinished chunks filled the heap while players explored).
     */
    private static final Semaphore RUNNING = new Semaphore(Math.max(1, Util.backgroundExecutor() instanceof ForkJoinPool pool ? pool.getParallelism() : Runtime.getRuntime().availableProcessors() - 1));
    /** Blender.of looks at old chunks up to 7 chunks away; one more to be safe. */
    private static final int OLD_RADIUS = 8;

    /** Which steps of a generator may move, and whether one of each has finished in the original way. */
    private static final class Plan {
        final boolean surface, carvers;
        /** Mods may prepare things in the first chunk. That has to be over before others start at the same time. */
        volatile boolean surfaceReady, carversReady;

        Plan(ChunkGenerator generator) {
            boolean original = generator.getClass() == NoiseBasedChunkGenerator.class && !Foreign.unsafe(ChunkStatus.class, true);
            surface = original && !Foreign.unsafe(SurfaceSystem.class, false);
            carvers = original && originalCarvers(generator);
        }
    }

    private Steps() {}

    static int use(Mode wanted) {
        // C2ME already does this, with its own order of work.
        boolean other = Platform.get().modIds().stream().anyMatch(id -> id.startsWith("c2me"));
        on = wanted == Mode.RUST && !other;
        RustCore.LOG.info("[ruby] surfaces and caves on all workers: {}{}", on, other ? " (left to C2ME)" : "");
        return on == (wanted == Mode.RUST) ? 1 : 0;
    }

    /** Carvers of mods may keep things between blocks that two threads must not share. */
    private static boolean originalCarvers(ChunkGenerator generator) {
        for (Holder<Biome> biome : generator.getBiomeSource().possibleBiomes()) {
            for (Holder<ConfiguredWorldCarver<?>> carver : generator.getBiomeGenerationSettings(biome).getCarvers(GenerationStep.Carving.AIR)) {
                Class<?> type = carver.value().worldCarver().getClass();
                if (!type.getName().startsWith("net.minecraft.") && Scan.problem(type.getName()) != null || Foreign.unsafe(type, false)) return false;
            }
        }
        return true;
    }

    private static Plan plan(ServerLevel level, ChunkGenerator generator) {
        Plan plan = PLANS.get(generator);
        if (plan != null) return plan;
        plan = new Plan(generator);
        Plan old = PLANS.putIfAbsent(generator, plan);
        if (old != null) return old;
        RustCore.LOG.info("[ruby] {}: surfaces {}, caves {}", level.dimension().location(), plan.surface ? "on all workers" : "one at a time", plan.carvers ? "on all workers" : "one at a time");
        return plan;
    }

    /**
     * Whether this step of this thread should go to the workers. Near old (pre-1.18) chunks the step stays: Blender.of
     * computes their blending data from their blocks, which the original only ever does on its one thread and before
     * the old chunk's own step writes. Same check as Blender.of, with a radius one chunk wider than its 7.
     */
    public static boolean moves(ChunkStatus step, ServerLevel level, ChunkGenerator generator, ChunkPos pos) {
        if (!on || step != ChunkStatus.SURFACE && step != ChunkStatus.CARVERS) return false;
        Plan plan = plan(level, generator);
        boolean moves = step == ChunkStatus.SURFACE ? plan.surface && plan.surfaceReady : plan.carvers && plan.carversReady;
        return moves && !level.getChunkSource().chunkMap.isOldChunkAround(pos, OLD_RADIUS);
    }

    /** Called when a step has finished on the thread that started it. */
    public static void finished(ChunkStatus step, ChunkGenerator generator) {
        if (!on || step != ChunkStatus.SURFACE && step != ChunkStatus.CARVERS) return;
        Plan plan = PLANS.get(generator);
        if (plan == null) return;
        if (step == ChunkStatus.SURFACE) plan.surfaceReady = true;
        else plan.carversReady = true;
    }

    /** The step on another worker, or null when all workers are busy with moved steps: then the caller runs it as the original does. */
    public static CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> move(ServerLevel level, ChunkPos pos, Supplier<CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>> step) {
        if (!RUNNING.tryAcquire()) return null;
        CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> moved;
        try {
            moved = start(level, pos, step);
        } catch (Throwable e) {
            RUNNING.release();
            throw e;
        }
        return moved.whenComplete((result, error) -> RUNNING.release());
    }

    private static CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> start(ServerLevel level, ChunkPos pos, Supplier<CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>> step) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return step.get();
            } catch (Throwable e) {
                // As the original does for steps on its own thread.
                CrashReport report = CrashReport.forThrowable(e, "Exception generating new chunk");
                report.addCategory("Chunk to be generated").setDetail("Location", pos.x + "," + pos.z);
                level.getServer().execute(() -> {
                    throw new ReportedException(report);
                });
                throw new ReportedException(report);
            }
        }, Util.backgroundExecutor()).thenCompose(f -> f);
    }
}
