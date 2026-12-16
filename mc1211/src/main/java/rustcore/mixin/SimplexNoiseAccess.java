package rustcore.mixin;

import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SimplexNoise.class)
public interface SimplexNoiseAccess {
    @Accessor("p")
    int[] rustcore$p();
}
