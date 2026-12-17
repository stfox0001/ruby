package rustcore.mixin.ordered;

import java.util.function.BiFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.ordered.Audit;
import rustcore.ordered.Slab;

/**
 * Slab reads in BlockCollisions.computeNext (plan 5.2). Only with kind SLAB (OrderedPlugin). Owner: part A.
 * 1.20.1 and Forge 47.4 have the same body: the cursor walks floor(min - 1e-7) - 1 .. floor(max + 1e-7) + 1 on each axis, gets the
 * chunk with collisionGetter.getChunkForCollisions (kept as it is) and reads chunk.getBlockState(pos). The slab answers only when the
 * whole cursor lies inside it, the getter is the entity's own level, the iterator is not the suffocation one, and the chunk is a
 * plain LevelChunk (whose getBlockState is what the copies hold). Everything after the read (shape, tests, order) is untouched.
 */
@Mixin(BlockCollisions.class)
public abstract class SlabCollisionsMixin {
    @Unique
    private Slab rustcore$slab;

    @Inject(method = "<init>(Lnet/minecraft/world/level/CollisionGetter;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;ZLjava/util/function/BiFunction;)V", at = @At("RETURN"))
    private void rustcore$slab(CollisionGetter getter, Entity entity, AABB box, boolean onlySuffocating, BiFunction<BlockPos.MutableBlockPos, VoxelShape, ?> result, CallbackInfo ci) {
        if (entity == null || onlySuffocating || !(getter instanceof Level level)) return;
        Slab slab = Slab.of(entity, level);
        if (slab == null) return;
        int y1 = Mth.floor(box.minY - 1.0E-7) - 1, y2 = Mth.floor(box.maxY + 1.0E-7) + 1;
        if (level.isOutsideBuildHeight(y1) || level.isOutsideBuildHeight(y2)) return;
        if (slab.containsCells(Mth.floor(box.minX - 1.0E-7) - 1, y1, Mth.floor(box.minZ - 1.0E-7) - 1, Mth.floor(box.maxX + 1.0E-7) + 1, y2, Mth.floor(box.maxZ + 1.0E-7) + 1)) rustcore$slab = slab;
    }

    @Redirect(method = "computeNext", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/BlockGetter;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState rustcore$state(BlockGetter chunk, BlockPos pos) {
        Slab slab = rustcore$slab;
        if (slab != null && chunk.getClass() == LevelChunk.class) {
            BlockState state = slab.state(pos.getX(), pos.getY(), pos.getZ());
            if (state != null) {
                if (slab.audit()) return Audit.state(state, chunk.getBlockState(pos), pos.getX(), pos.getY(), pos.getZ(), "BlockCollisions");
                if (slab.sample()) slab.answered(pos.getX(), pos.getY(), pos.getZ(), () -> chunk.getBlockState(pos));
                else slab.answered();
                return state;
            }
        }
        return chunk.getBlockState(pos);
    }
}
