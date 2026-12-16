package rustcore.mixin.free;

import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The late install of free regions (rustcore.free.LateStart): whether a chunk is loaded (setLoaded(true) and not unloaded yet). */
@Mixin(LevelChunk.class)
public interface LateAccess {
    @Accessor("loaded")
    boolean rustcore$loaded();
}
