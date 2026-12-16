package rustcore.mixin;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PerlinNoise.class)
public interface PerlinNoiseAccess {
    @Accessor("noiseLevels")
    ImprovedNoise[] rustcore$levels();

    @Accessor("amplitudes")
    DoubleList rustcore$amplitudes();

    @Accessor("lowestFreqInputFactor")
    double rustcore$input();

    @Accessor("lowestFreqValueFactor")
    double rustcore$value();
}
