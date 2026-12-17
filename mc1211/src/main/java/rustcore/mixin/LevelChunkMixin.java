package rustcore.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.PathColumn;
import rustcore.SettledFluids;

@Mixin(LevelChunk.class)
abstract class LevelChunkMixin implements PathColumn.OfChunk {
    @Unique
    private PathColumn rustcore$column;

    @Override
    public PathColumn rustcore$column() {
        return rustcore$column;
    }

    @Override
    public void rustcore$column(PathColumn column) {
        rustcore$column = column;
    }

    @Unique
    private SettledFluids.Scan rustcore$scan;

    @Inject(method = "postProcessGeneration", at = @At("HEAD"))
    private void rustcore$begin(CallbackInfo ci) {
        rustcore$scan = SettledFluids.begin((LevelChunk) (Object) this);
    }

    @Redirect(method = "postProcessGeneration", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/material/FluidState;tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)V"))
    private void rustcore$tick(FluidState state, ServerLevel level, BlockPos pos, BlockState block) {
        SettledFluids.tick(rustcore$scan, state, level, pos, block);
    }

    @Inject(method = "postProcessGeneration", at = @At("RETURN"))
    private void rustcore$end(CallbackInfo ci) {
        if (rustcore$scan != null) SettledFluids.end(rustcore$scan);
        rustcore$scan = null;
    }
}
