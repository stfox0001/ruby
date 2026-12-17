package rustcore.mixin.free;

import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.NaturalSpawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ServerChunkCache.class)
public interface ChunkCacheAccess {
    @org.spongepowered.asm.mixin.gen.Invoker("runDistanceManagerUpdates")
    boolean rustcore$updateDistances();

    @org.spongepowered.asm.mixin.gen.Invoker("collectTickingChunks")
    void rustcore$collect(java.util.List<net.minecraft.world.level.chunk.LevelChunk> chunks);

    @org.spongepowered.asm.mixin.gen.Invoker("broadcastChangedChunks")
    void rustcore$broadcast(net.minecraft.util.profiling.ProfilerFiller profiler);

    @Accessor("chunkHoldersToBroadcast")
    java.util.Set<net.minecraft.server.level.ChunkHolder> rustcore$changed();

    @Accessor("distanceManager")
    DistanceManager rustcore$distanceManager();

    @Accessor("spawnEnemies")
    boolean rustcore$spawnEnemies();

    @Accessor("spawnFriendlies")
    boolean rustcore$spawnFriendlies();

    @Accessor("lastSpawnState")
    void rustcore$lastSpawnState(NaturalSpawner.SpawnState state);
}
