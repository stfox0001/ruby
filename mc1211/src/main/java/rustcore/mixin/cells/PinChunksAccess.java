package rustcore.mixin.cells;

import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Pinning for the cells (rustcore.Pinned): the level's distance manager, for its tickets. */
@Mixin(ServerChunkCache.class)
public interface PinChunksAccess {
    @Accessor("distanceManager")
    DistanceManager rustcore$pinDistanceManager();
}
