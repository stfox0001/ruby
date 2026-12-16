package rustcore.mixin;

import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ImprovedNoise.class)
public interface ImprovedNoiseAccess {
    @Accessor("p")
    byte[] rustcore$p();
}
