package rustcore.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * 1.20.6: evaluateBlockPathType is gone (doors and rails are handled inside getPathTypeWithinMobBB) and getBlockPathTypeRaw became
 * getPathTypeFromState. The public static getPathTypeStatic and checkNeighbourBlocks need no invoker.
 */
@Mixin(WalkNodeEvaluator.class)
public interface WalkNodeEvaluatorAccess {
    /** The path type of one block from its state (what PathTypeCache stores), protected static in WalkNodeEvaluator. */
    @Invoker("getPathTypeFromState")
    static PathType rustcore$fromState(BlockGetter level, BlockPos pos) {
        throw new AssertionError();
    }
}
