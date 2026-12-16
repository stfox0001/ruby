package rustcore.mixin.free;

import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import net.minecraft.world.level.levelgen.ThreadSafeLegacyRandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Item 11: see RandomSeedAccess. */
@SuppressWarnings("deprecation")
@Mixin(ThreadSafeLegacyRandomSource.class)
public interface SafeLegacySeedAccess {
    @Accessor("seed")
    AtomicLong rustcore$seed();

    @Accessor("gaussianSource")
    MarsagliaPolarGaussian rustcore$gaussian();
}
