package rustcore.free;

import java.util.ArrayList;
import java.util.Collections;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import rustcore.mixin.free.ChunkCacheAccess;
import rustcore.mixin.free.ChunkMapAccess;

/** ServerChunkCache.tickChunks for the parked level, independent of mod caches of ticking chunks. */
final class LevelChunks {
    private LevelChunks() {}

    private record Entry(ChunkHolder holder, LevelChunk chunk) {}

    static void tick(FreeLevel fl, long elapsed) {
        var level = fl.level;
        ServerChunkCache cache = level.getChunkSource();
        var map = (ChunkMapAccess) cache.chunkMap;
        if (!fl.runsNormally()) {
            // Carpet freezes gameplay but broadcasts in shuffled holder order without level draws.
            var holders = new ArrayList<ChunkHolder>();
            map.rustcore$chunks().forEach(holders::add);
            Collections.shuffle(holders);
            for (ChunkHolder holder : holders) {
                LevelChunk chunk = holder.getTickingChunk();
                if (chunk != null) holder.broadcastChanges(chunk);
            }
            map.rustcore$tickTracker();
            Carpet.spawnWindow(fl, false);
            return;
        }

        ChunkTickCompat.startChunks(level);
        var access = (ChunkCacheAccess) cache;
        var distance = access.rustcore$distanceManager();
        int speed = level.getGameRules().getInt(GameRules.RULE_RANDOMTICKING);
        boolean persistent = level.getLevelData().getGameTime() % 400L == 0;
        int count = distance.getNaturalSpawnChunkCount();
        if (Carpet.SPAWN_TRACKING) Carpet.beginCycle(fl, count);
        Iterable<Entity> entities = level.getAllEntities();
        var excluded = NoTickCompat.noTickOnly(level);
        if (excluded != null) {
            var included = new ArrayList<Entity>();
            for (Entity e : entities) if (!excluded.contains(e.chunkPosition().toLong())) included.add(e);
            entities = included;
        }
        var state = NaturalSpawner.createState(count, entities, (pos, consumer) -> {
            ChunkHolder h = map.rustcore$visible(pos);
            if (h != null) { LevelChunk c = h.getFullChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).orElse(null); if (c != null) consumer.accept(c); }
        }, new LocalMobCapCalculator(cache.chunkMap));
        access.rustcore$lastSpawnState(state);
        var broadcastOnly = NoTickCompat.BROADCAST ? new ArrayList<Entry>() : null;
        var list = ChunkOrder.collect(map.rustcore$chunks(), count, holder -> {
            LevelChunk chunk = holder.getTickingChunk();
            if (chunk != null) return new Entry(holder, chunk);
            if (broadcastOnly != null && (chunk = NoTickCompat.accessible(holder)) != null)
                broadcastOnly.add(new Entry(holder, chunk));
            return null;
        });
        boolean spawning = level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING);
        for (RegionData d : fl.all()) d.lastChunks = 0;
        ChunkOrder.shuffle(list, level.random::nextInt);
        for (Entry entry : list) {
            LevelChunk chunk = entry.chunk;
            var pos = chunk.getPos();
            RegionData owner = fl.zoneOfChunk(pos.x, pos.z);
            owner.lastChunks++;
            owner.chunks++;
            if (owner.region.frozen()) continue;
            if (!(level.isNaturalSpawningAllowed(pos) && map.rustcore$playerCloseForSpawning(pos))
                    && !rustcore.Platform.get().shouldForceTicks(distance, pos.toLong())) continue;
            chunk.incrementInhabitedTime(elapsed);
            if (spawning && (access.rustcore$spawnEnemies() || access.rustcore$spawnFriendlies())
                    && level.getWorldBorder().isWithinBounds(pos)) {
                NaturalSpawner.spawnForChunk(level, chunk, state, access.rustcore$spawnFriendlies(),
                    access.rustcore$spawnEnemies(), persistent);
            }
            // Vanilla advances Level.randValue and draws weather and block ticks from Level.random.
            if (level.shouldTickBlocksAt(pos.toLong())) level.tickChunk(chunk, speed);
        }
        if (spawning) level.tickCustomSpawners(access.rustcore$spawnEnemies(), access.rustcore$spawnFriendlies());
        for (Entry entry : list) entry.holder.broadcastChanges(entry.chunk);
        if (broadcastOnly != null) for (Entry entry : broadcastOnly) entry.holder.broadcastChanges(entry.chunk);
        map.rustcore$tickTracker();
        if (Carpet.SPAWN_TRACKING) Carpet.endCycle(fl);
    }
}
