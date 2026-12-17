package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.entity.MobCategory;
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

    static void tick(FreeLevel fl, long elapsed) {
        var level = fl.level;
        ServerChunkCache cache = level.getChunkSource();
        var map = (ChunkMapAccess) cache.chunkMap;
        var access = (ChunkCacheAccess) cache;
        if (level.isDebug()) return;
        if (!fl.runsNormally()) {
            access.rustcore$broadcast(net.minecraft.util.profiling.Profiler.get());
            Carpet.spawnWindow(fl, false);
            return;
        }

        ChunkTickCompat.startChunks(level);
        var distance = access.rustcore$distanceManager();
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
        boolean spawning = level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING);
        int speed = level.getGameRules().getInt(GameRules.RULE_RANDOMTICKING);
        boolean enemies = access.rustcore$spawnEnemies(), friendlies = access.rustcore$spawnFriendlies();
        List<MobCategory> categories = spawning && (enemies || friendlies)
            ? NaturalSpawner.getFilteredSpawningCategories(state, friendlies, enemies, level.getLevelData().getGameTime() % 400L == 0)
            : List.of();
        // Candidate selection, including NeoForge ticket policy, belongs to ChunkMap.
        var list = new ArrayList<LevelChunk>();
        map.rustcore$collect(list);
        net.minecraft.Util.shuffle(list, level.random);
        for (RegionData d : fl.all()) d.lastChunks = 0;
        for (LevelChunk chunk : list) {
            var pos = chunk.getPos();
            RegionData owner = fl.zoneOfChunk(pos.x, pos.z);
            owner.lastChunks++;
            owner.chunks++;
            if (owner.region.frozen()) continue;
            access.rustcore$spawn(chunk, elapsed, categories, state);
        }
        // Independent simulation order. A forced chunk can tick even without a nearby player.
        map.rustcore$forEachBlock(chunk -> {
            var pos = chunk.getPos();
            if (!fl.zoneOfChunk(pos.x, pos.z).region.frozen()) level.tickChunk(chunk, speed);
        });
        if (spawning) level.tickCustomSpawners(access.rustcore$spawnEnemies(), access.rustcore$spawnFriendlies());
        // C2ME may expose non-ticking holders; deliver those before vanilla clears the pending set.
        if (NoTickCompat.BROADCAST) {
            for (ChunkHolder h : new ArrayList<>(access.rustcore$changed())) {
                if (h.getTickingChunk() != null) continue;
                LevelChunk c = NoTickCompat.accessible(h);
                if (c != null) h.broadcastChanges(c);
            }
        }
        access.rustcore$broadcast(net.minecraft.util.profiling.Profiler.get());
        // The caller ticks the tracker after tickChunks, including on frozen and debug ticks.
        if (Carpet.SPAWN_TRACKING) Carpet.endCycle(fl);
    }
}
