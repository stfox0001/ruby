package rustcore.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.LavaFluid;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.SettledFluids;

/** The only way a fluid tick of a source can touch the world. */
@Mixin({FlowingFluid.class, LavaFluid.class})
abstract class ShadowFluidMixin {
    @Inject(method = "spreadTo", at = @At("HEAD"))
    private void rustcore$spreadTo(LevelAccessor level, BlockPos pos, BlockState state, Direction direction, FluidState fluid, CallbackInfo ci) {
        SettledFluids.changed();
    }
}
