package rustcore.mixin.free;

import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Item 11: see RandomSeedAccess. */
@Mixin(LegacyRandomSource.class)
public interface LegacySeedAccess {
    @Accessor("seed")
    AtomicLong rustcore$seed();

    @Accessor("gaussianSource")
    MarsagliaPolarGaussian rustcore$gaussian();
}
