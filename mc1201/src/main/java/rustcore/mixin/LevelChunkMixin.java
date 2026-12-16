package rustcore.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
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

    @Redirect(method = "postProcessGeneration", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/material/FluidState;tick(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)V"))
    private void rustcore$tick(FluidState state, Level level, BlockPos pos) {
        SettledFluids.tick(rustcore$scan, state, level, pos);
    }

    @Inject(method = "postProcessGeneration", at = @At("RETURN"))
    private void rustcore$end(CallbackInfo ci) {
        if (rustcore$scan != null) SettledFluids.end(rustcore$scan);
        rustcore$scan = null;
    }
}
