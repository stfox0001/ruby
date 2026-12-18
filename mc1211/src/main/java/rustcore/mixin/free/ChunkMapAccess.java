package rustcore.mixin.free;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ChunkMap.class)
public interface ChunkMapAccess {
    @Accessor("level")
    net.minecraft.server.level.ServerLevel rustcore$level();

    /** Values are ChunkMap.TrackedEntity, reached through {@link TrackedAccess}. */
    @Accessor("entityMap")
    Int2ObjectMap<?> rustcore$entityMap();

    @Invoker("getPlayerViewDistance")
    int rustcore$trackerViewDistance(ServerPlayer player);

    @org.spongepowered.asm.mixin.Mutable
    @Accessor("entityMap")
    void rustcore$setEntityMap(Int2ObjectMap<?> map);

    @Accessor("mainThreadExecutor")
    net.minecraft.util.thread.BlockableEventLoop<Runnable> rustcore$mainExecutor();

    @Invoker("getVisibleChunkIfPresent")
    ChunkHolder rustcore$visible(long pos);

    /** Replaced on promotion. Hold one published view for a full read-only walk. */
    @Accessor("visibleChunkMap")
    it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<ChunkHolder> rustcore$visibleMap();

    @Invoker("collectSpawningChunks")
    void rustcore$collect(java.util.List<net.minecraft.world.level.chunk.LevelChunk> chunks);

    @Invoker("forEachBlockTickingChunk")
    void rustcore$forEachBlock(java.util.function.Consumer<net.minecraft.world.level.chunk.LevelChunk> consumer);

    @Invoker("anyPlayerCloseEnoughForSpawningInternal")
    boolean rustcore$closeInternal(ChunkPos pos);

    @Invoker("anyPlayerCloseEnoughForSpawning")
    boolean rustcore$playerCloseForSpawning(ChunkPos pos);

    @Accessor("playerMap")
    net.minecraft.server.level.PlayerMap rustcore$playerMap();

    @Invoker("updateChunkTracking")
    void rustcore$updateChunkTracking(net.minecraft.server.level.ServerPlayer player);

    @Invoker("tick")
    void rustcore$tickTracker();

    /** The late install of free regions (rustcore.free.LateStart) finds every loaded chunk in these and in the visible map. */
    @Accessor("updatingChunkMap")
    it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<ChunkHolder> rustcore$updating();

    @Accessor("pendingUnloads")
    it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<ChunkHolder> rustcore$pendingUnloads();
}
