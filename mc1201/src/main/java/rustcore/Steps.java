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

/** Offloads vanilla SURFACE and CARVERS chunk-generation steps to background workers when safe.
 * Steps touched by mods with shared state stay on the original serial executor. */
public final class Steps {
    private static final Map<ChunkGenerator, Plan> PLANS = Collections.synchronizedMap(new WeakHashMap<>());
    private static volatile boolean on;
    /** Caps in-flight moved steps to worker parallelism so excess chunks stay in vanilla's priority queue. */
    private static final Semaphore RUNNING = new Semaphore(Math.max(1, Util.backgroundExecutor() instanceof ForkJoinPool pool ? pool.getParallelism() : Runtime.getRuntime().availableProcessors() - 1));
    private static final int OLD_RADIUS = 8;

    private static final class Plan {
        final boolean surface, carvers;
        /** Wait until one chunk finishes serially so lazy mod initialization completes before parallel runs. */
        volatile boolean surfaceReady, carversReady;

        Plan(ChunkGenerator generator) {
            boolean original = generator.getClass() == NoiseBasedChunkGenerator.class && !Foreign.unsafe(ChunkStatus.class, true);
            surface = original && !Foreign.unsafe(SurfaceSystem.class, false);
            carvers = original && originalCarvers(generator);
        }
    }

    private Steps() {}

    static int use(Mode wanted) {
        boolean other = Platform.get().modIds().stream().anyMatch(id -> id.startsWith("c2me"));
        on = wanted == Mode.RUST && !other;
        RustCore.LOG.info("[ruby] surfaces and caves on all workers: {}{}", on, other ? " (left to C2ME)" : "");
        return on == (wanted == Mode.RUST) ? 1 : 0;
    }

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

    /** True if this step may run on a background worker; skips chunks near pre-1.18 chunks where Blender.of mutates state serially. */
    public static boolean moves(ChunkStatus step, ServerLevel level, ChunkGenerator generator, ChunkPos pos) {
        if (!on || step != ChunkStatus.SURFACE && step != ChunkStatus.CARVERS) return false;
        Plan plan = plan(level, generator);
        boolean moves = step == ChunkStatus.SURFACE ? plan.surface && plan.surfaceReady : plan.carvers && plan.carversReady;
        return moves && !level.getChunkSource().chunkMap.isOldChunkAround(pos, OLD_RADIUS);
    }

    public static void finished(ChunkStatus step, ChunkGenerator generator) {
        if (!on || step != ChunkStatus.SURFACE && step != ChunkStatus.CARVERS) return;
        Plan plan = PLANS.get(generator);
        if (plan == null) return;
        if (step == ChunkStatus.SURFACE) plan.surfaceReady = true;
        else plan.carversReady = true;
    }

    /** Runs the step on a background worker, or returns null when all slots are busy so the caller runs it serially. */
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
