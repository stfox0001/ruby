package rustcore.mixin;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The 4-entry lookup cache of ServerChunkCache, so that SettledFluids can put it back after its neighbour lookups. */
@Mixin(ServerChunkCache.class)
public interface ChunkCacheLastAccess {
    @Accessor("lastChunkPos")
    long[] rustcore$lastChunkPos();

    @Accessor("lastChunkStatus")
    ChunkStatus[] rustcore$lastChunkStatus();

    @Accessor("lastChunk")
    ChunkAccess[] rustcore$lastChunk();
}
