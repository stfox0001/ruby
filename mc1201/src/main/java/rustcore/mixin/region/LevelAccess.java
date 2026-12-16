package rustcore.mixin.region;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Level.class)
public interface LevelAccess {
    @Accessor("thread")
    Thread rustcore$thread();

    @Mutable
    @Accessor("thread")
    void rustcore$thread(Thread thread);

    @Mutable
    @Accessor("random")
    void rustcore$random(RandomSource random);
}
