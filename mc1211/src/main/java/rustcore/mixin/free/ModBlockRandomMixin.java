package rustcore.mixin.free;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.ModLanes;

@Mixin(BlockBehaviour.BlockStateBase.class)
abstract class ModBlockRandomMixin {
    @Inject(method = "randomTick", at = @At("HEAD"), cancellable = true)
    private void rustcore$random(ServerLevel level, BlockPos pos, RandomSource random, CallbackInfo ci) {
        BlockState state = (BlockState) (Object) this;
        var owner = state.getBlock();
        if (ModLanes.needsServer(owner)) {
            // Never retain a mutable position or a worker's random source across the window.
            BlockPos at = pos.immutable();
            ModLanes.enqueue(() -> {
                if (level.hasChunkAt(at) && level.getBlockState(at) == state)
                    state.randomTick(level, at, level.getRandom());
            });
            ci.cancel();
        } else ModLanes.work(owner);
    }
}
