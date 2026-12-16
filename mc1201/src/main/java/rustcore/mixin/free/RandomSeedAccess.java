package rustcore.mixin.free;

import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Item 11 (rustcore.free.RandomState): the state of the level's random read and written without a draw, so the regions' own copy of the
 * level's sequence starts where the level's source stood. Subclasses that check the drawing thread (uwrad, C2ME) keep their state here.
 */
@Mixin(SingleThreadedRandomSource.class)
public interface RandomSeedAccess {
    @Accessor("seed")
    long rustcore$seed();

    @Accessor("seed")
    void rustcore$setSeed(long seed);

    @Accessor("gaussianSource")
    MarsagliaPolarGaussian rustcore$gaussian();
}
