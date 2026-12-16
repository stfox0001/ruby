package rustcore.mixin.ordered;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Kind slab: the visible chunk holder, for LookBatch's gather. The free regions' ChunkMapAccess exists only with -Druby.regions=free,
 * and ServerChunkCache.getChunkNow would count "getChunkNow" in the profiler and change its last-chunk cache. Applies only with kind slab on.
 */
@Mixin(ChunkMap.class)
public interface SlabChunkMapAccess {
    @Invoker("getVisibleChunkIfPresent")
    ChunkHolder rustcore$slabVisible(long pos);
}
