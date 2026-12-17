package rustcore.mixin.region;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Region;
import rustcore.region.Why;

@Mixin(Level.class)
abstract class LevelMixin {
    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z", at = @At("HEAD"), cancellable = true)
    private void rustcore$block(BlockPos pos, BlockState state, int flags, int depth, CallbackInfoReturnable<Boolean> cir) {
        Region r = Phase.stop(Why.BLOCK);
        if (r == null) return;
        try {
            cir.setReturnValue(((Level) (Object) this).setBlock(pos, state, flags, depth));
        } finally {
            r.leave();
        }
    }

    /** The original gives null to every other thread. What is given out may be changed later, so a foreign one stops the others to the end. */
    @Inject(method = "getBlockEntity", at = @At("HEAD"), cancellable = true)
    private void rustcore$blockEntity(BlockPos pos, CallbackInfoReturnable<BlockEntity> cir) {
        Region r = Phase.region();
        Level level = (Level) (Object) this;
        if (r == null || level.isClientSide() || level.isOutsideBuildHeight(pos)) return;
        r.blockEntity(level, pos);
        if (!r.observed() && !r.exclusive()) cir.setReturnValue(level.getChunkAt(pos).getBlockEntity(pos, LevelChunk.EntityCreationType.IMMEDIATE));
    }

    /** Comes just before a tick is scheduled, and decides the order of ticks. */
    @Inject(method = "nextSubTickCount", at = @At("HEAD"))
    private void rustcore$tickOrder(CallbackInfoReturnable<Long> cir) {
        Phase.hold(Why.SCHEDULE);
    }
}
