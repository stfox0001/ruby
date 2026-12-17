package rustcore.mixin.free;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.ModLanes;

@Mixin(FluidState.class)
abstract class ModFluidRandomMixin {
    @Inject(method = "randomTick", at = @At("HEAD"), cancellable = true)
    private void rustcore$random(ServerLevel level, BlockPos pos, RandomSource random, CallbackInfo ci) {
        FluidState state = (FluidState) (Object) this;
        var owner = state.getType();
        if (ModLanes.needsServer(owner)) {
            // Never retain a mutable position or a worker's random source across the window.
            BlockPos at = pos.immutable();
            ModLanes.enqueue(() -> {
                if (level.hasChunkAt(at) && level.getFluidState(at) == state)
                    state.randomTick(level, at, level.getRandom());
            });
            ci.cancel();
        } else ModLanes.work(owner);
    }
}
