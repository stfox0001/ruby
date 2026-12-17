package rustcore.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.SettledFluids;

@Mixin(Level.class)
abstract class ShadowLevelMixin {
    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z", at = @At("HEAD"))
    private void rustcore$setBlock(BlockPos pos, BlockState state, int flags, int depth, CallbackInfoReturnable<Boolean> cir) {
        Level level = (Level) (Object) this;
        // Vanilla returns false here before it reads any chunk; reading the block would load or generate one.
        if (level.isOutsideBuildHeight(pos) || !level.isClientSide() && level.isDebug()) return;
        // The chunk loop sets many blocks to what they already are. That changes nothing.
        if (level.getBlockState(pos) != state) SettledFluids.changed();
    }
}
