package rustcore.mixin.ordered;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.ordered.Slab;

/**
 * Slab reads in checkInsideBlocks and the friction and speed blocks (plan 5.2); the feet block is SlabFeetMixin. Only with kind SLAB.
 * Owner: part A. Each redirect replaces one level.getBlockState(pos) by {@link Slab#read}, which returns the same instance or runs
 * the original; nothing else in the method changes. Positions outside the slab, or a read set that changed in between (a block
 * that entityInside changed, for example), run the original read.
 *
 * <p>isInWall is left alone: its read sits in a lambda, and replacing the lambda would skip foreign mixins on it (and on the box it
 * captures). It reads one to four cells once per tick, so the slab saves next to nothing there.
 */
@Mixin(Entity.class)
public abstract class SlabEntityMixin {
    // The cell visitor is a lambda. Match it by name only: its parameters differ between 1.21.9 and 1.21.10.
    // Loom fixes the first name to the 1.21.10 parameters; the second line is the 1.21.9 visitor in intermediary names.
    @Redirect(method = {"/^(?:lambda[$]checkInsideBlocks[$][0-9]+|method_67632)$/",
        "method_67632(ILjava/util/concurrent/atomic/AtomicInteger;ZLnet/minecraft/class_243;Lnet/minecraft/class_243;Lit/unimi/dsi/fastutil/longs/LongSet;Lnet/minecraft/class_10774$class_10775;Lnet/minecraft/class_2338;I)Z"}, require = 1, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState rustcore$inside(Level level, BlockPos pos) {
        return Slab.read((Entity) (Object) this, level, pos, "checkInsideBlocks");
    }

    @Redirect(method = "getOnPos(F)Lnet/minecraft/core/BlockPos;", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState rustcore$onPos(Level level, BlockPos pos) {
        return Slab.read((Entity) (Object) this, level, pos, "getOnPos");
    }

    @Redirect(method = {"getBlockJumpFactor", "getBlockSpeedFactor"}, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState rustcore$factor(Level level, BlockPos pos) {
        return Slab.read((Entity) (Object) this, level, pos, "blockFactor");
    }
}
