package rustcore.mixin;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.Terrain;

/** Times whole chunks, to see which formulas are really faster. */
@Mixin(NoiseBasedChunkGenerator.class)
abstract class NoiseGeneratorMixin {
    @Inject(method = "doCreateBiomes", at = @At("HEAD"))
    private void rustcore$biomes(CallbackInfo ci) {
        Terrain.begin();
    }

    @Inject(method = "doCreateBiomes", at = @At("RETURN"))
    private void rustcore$biomesDone(Blender blender, RandomState random, StructureManager structures, ChunkAccess chunk, CallbackInfo ci) {
        Terrain.end(chunk, false);
    }

    @Inject(method = "doFill", at = @At("HEAD"))
    private void rustcore$fill(CallbackInfoReturnable<ChunkAccess> cir) {
        Terrain.begin();
    }

    @Inject(method = "doFill", at = @At("RETURN"))
    private void rustcore$fillDone(Blender blender, StructureManager structures, RandomState random, ChunkAccess chunk, int bottom, int cells, CallbackInfoReturnable<ChunkAccess> cir) {
        Terrain.end(chunk, true);
    }
}
