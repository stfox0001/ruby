package rustcore.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(WalkNodeEvaluator.class)
public interface WalkNodeEvaluatorAccess {
    @Invoker("evaluateBlockPathType")
    BlockPathTypes rustcore$evaluate(BlockGetter level, BlockPos mob, BlockPathTypes type);

    @Invoker("getBlockPathTypeRaw")
    static BlockPathTypes rustcore$raw(BlockGetter level, BlockPos pos) {
        throw new AssertionError();
    }
}
