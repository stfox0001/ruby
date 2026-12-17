package rustcore.mixin.free;

import net.minecraft.world.ticks.LevelChunkTicks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import rustcore.free.FreeLevel;
import rustcore.free.FreeTicks;

/** Plan section 7: a registered container saves and unpacks with its owner's tick clock instead of the passed game time. */
@Mixin(LevelChunkTicks.class)
abstract class ChunkTicksMixin<T> implements FreeTicks {
    @Unique
    private FreeLevel rustcore$fl;
    @Unique
    private long rustcore$section;

    @Override
    public void rustcore$owner(FreeLevel level, long section) {
        rustcore$fl = level;
        rustcore$section = section;
    }

    @Override
    public FreeLevel rustcore$level() {
        return rustcore$fl;
    }

    @ModifyVariable(method = "pack(J)Ljava/util/List;", at = @At("HEAD"), argsOnly = true)
    private long rustcore$saveTime(long time) {
        FreeLevel fl = rustcore$fl;
        return fl == null ? time : fl.tickTimeOf(rustcore$section);
    }

    @ModifyVariable(method = "unpack", at = @At("HEAD"), argsOnly = true)
    private long rustcore$unpackTime(long time) {
        FreeLevel fl = rustcore$fl;
        return fl == null ? time : fl.tickTimeOf(rustcore$section);
    }
}
