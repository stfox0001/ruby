package rustcore.mixin;

import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(BlendedNoise.class)
public interface BlendedNoiseAccess {
    @Accessor("minLimitNoise")
    PerlinNoise rustcore$low();

    @Accessor("maxLimitNoise")
    PerlinNoise rustcore$high();

    @Accessor("mainNoise")
    PerlinNoise rustcore$main();

    @Accessor("xzMultiplier")
    double rustcore$xz();

    @Accessor("yMultiplier")
    double rustcore$y();

    @Accessor("xzFactor")
    double rustcore$xzFactor();

    @Accessor("yFactor")
    double rustcore$yFactor();

    @Accessor("smearScaleMultiplier")
    double rustcore$smear();
}
