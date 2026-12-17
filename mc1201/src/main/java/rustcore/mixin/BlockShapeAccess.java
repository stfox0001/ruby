package rustcore.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * 1.20.6: BlockBehaviour.getCollisionShape(BlockState, BlockGetter, BlockPos, CollisionContext) is protected. PathTable asks the block
 * itself (not BlockStateBase.getCollisionShape, whose mixins PathGates checks), as on 1.20.1; the invoker dispatches virtually like the
 * old public call did.
 */
@Mixin(BlockBehaviour.class)
public interface BlockShapeAccess {
    @Invoker("getCollisionShape")
    VoxelShape rustcore$collisionShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context);
}
