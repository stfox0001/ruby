package rustcore.mixin;

import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.profiling.metrics.MetricCategory;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.Target;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.PathSearch;

@Mixin(PathFinder.class)
abstract class PathFinderMixin {
    @Shadow
    private java.util.function.BooleanSupplier captureDebug;
    @Shadow
    private int maxVisitedNodes;
    @Shadow
    @Final
    private NodeEvaluator nodeEvaluator;

    @Inject(method = "findPath(Lnet/minecraft/world/level/pathfinder/Node;Ljava/util/Map;FIF)Lnet/minecraft/world/level/pathfinder/Path;", at = @At("HEAD"), cancellable = true)
    private void rustcore$search(Node start, Map<Target, BlockPos> targets, float range, int reach, float multiplier, CallbackInfoReturnable<Path> cir) {
        // Only the vanilla search records its visited nodes and heap for the debug overlay.
        if (captureDebug.getAsBoolean()) return;
        Path path = PathSearch.begin((PathFinder) (Object) this, nodeEvaluator, maxVisitedNodes, start, targets, range, reach, multiplier);
        if (path != null) {
            // The profiler section of the original findPath, which this answer replaces. Only then: when the original runs, it opens its own.
            ProfilerFiller profiler = net.minecraft.util.profiling.Profiler.get();
            profiler.push("find_path");
            profiler.markForCharting(MetricCategory.PATH_FINDING);
            profiler.pop();
            cir.setReturnValue(path);
        }
    }

    @Inject(method = "findPath(Lnet/minecraft/world/level/pathfinder/Node;Ljava/util/Map;FIF)Lnet/minecraft/world/level/pathfinder/Path;", at = @At("TAIL"))
    private void rustcore$compare(Node start, Map<Target, BlockPos> targets, float range, int reach, float multiplier, CallbackInfoReturnable<Path> cir) {
        PathSearch.end(nodeEvaluator, cir.getReturnValue());
    }
}
