package rustcore.mixin;

import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(DensityFunctions.EndIslandDensityFunction.class)
public interface EndIslandAccess {
    @Accessor("islandNoise")
    SimplexNoise rustcore$noise();
}
