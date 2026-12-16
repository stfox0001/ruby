package rustcore.mixin.free;

import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Item 11: the cached second gaussian of a random source, copied with its seed (rustcore.free.RandomState). */
@Mixin(MarsagliaPolarGaussian.class)
public interface GaussianAccess {
    @Accessor("nextNextGaussian")
    double rustcore$next();

    @Accessor("nextNextGaussian")
    void rustcore$setNext(double v);

    @Accessor("haveNextNextGaussian")
    boolean rustcore$have();

    @Accessor("haveNextNextGaussian")
    void rustcore$setHave(boolean v);
}
