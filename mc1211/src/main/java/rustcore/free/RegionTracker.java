package rustcore.free;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import rustcore.mixin.free.ChunkCacheAccess;
import rustcore.mixin.free.ChunkMapAccess;
import rustcore.mixin.free.TrackedAccess;

/** Partitions ChunkMap.tick() entity tracking by region so each region ticks its own entries;
 * players that change sections are broadcast to all entries in the window to match vanilla. */
final class RegionTracker {
    private RegionTracker() {}

    static void bucket(FreeLevel fl) {
        List<RegionData> regions = fl.all();
        if (!WindowDelta.ON) for (RegionData d : regions) d.tracked.clear();
        ChunkMapAccess chunks = (ChunkMapAccess) fl.level.getChunkSource().chunkMap;
        // Stationary players can change view distance. Refresh once while all workers are parked.
        for (ServerPlayer player : chunks.rustcore$playerMap().getAllPlayers()) chunks.rustcore$updateChunkTracking(player);
        Int2ObjectMap<?> map = chunks.rustcore$entityMap();
        if (!WindowDelta.ON) {
            for (Object o : map.values()) owner(fl, ((TrackedAccess) o).rustcore$entity()).tracked.add(o);
            return;
        }
        // Keep the authoritative map encounter order and tick-list owner check.
        fl.windowOwners.begin(fl);
        for (RegionData d : regions) d.trackerWrite = 0;
        for (Object o : map.values()) {
            RegionData d = owner(fl, ((TrackedAccess) o).rustcore$entity(), fl.windowOwners);
            WindowDelta.write(d.tracked, d.trackerWrite++, o);
        }
        for (RegionData d : regions) WindowDelta.end(d.tracked, d.trackerWrite);
    }

    /** Returns the owning region: in threaded mode the entity's tick-list zone, otherwise its position zone. */
    static RegionData owner(FreeLevel fl, Entity e) {
        return owner(fl, e, null);
    }

    private static RegionData owner(FreeLevel fl, Entity e, WindowDelta.Owners owners) {
        if (Global.THREADS) {
            RegionData z = ((FreeEntity) e).rustcore$zone();
            if (z != null && z.fl == fl) return z;
        }
        return owners == null ? fl.zoneOf(e) : owners.at(e);
    }

    /** Moves a tracker entry alongside its entity transfer; caller must hold the target region. */
    static void follow(FreeLevel fl, Entity e, RegionData from, RegionData to) {
        if (!Threads.onRegionThread()) return;
        Object o = ((ChunkMapAccess) fl.level.getChunkSource().chunkMap).rustcore$entityMap().get(e.getId());
        if (o == null) return;
        from.tracked.remove(o);
        if (!to.tracked.contains(o)) to.tracked.add(o);
    }

    static void tick(FreeLevel fl, RegionData d) {
        if (d.tracked.isEmpty()) return;
        Int2ObjectMap<?> map = ((ChunkMapAccess) fl.level.getChunkSource().chunkMap).rustcore$entityMap();
        DistanceManager dm = ((ChunkCacheAccess) fl.level.getChunkSource()).rustcore$distanceManager();
        List<ServerPlayer> all = fl.level.players();
        List<ServerPlayer> moved = null;
        boolean own = Threads.onRegionThread();
        // Copy on region threads: stopAll inside sendChanges can let another region's transfer
        // mutate d.tracked via follow().
        for (Object o : own ? new ArrayList<>(d.tracked) : d.tracked) {
            TrackedAccess t = (TrackedAccess) o;
            Entity e = t.rustcore$entity();
            if (map.get(e.getId()) != o) continue;
            if (own) {
                RegionData z = ((FreeEntity) e).rustcore$zone();
                if (z != null && z != d) continue;
            }
            SectionPos was = t.rustcore$lastSectionPos(), now = SectionPos.of(e);
            boolean changed = !Objects.equals(was, now);
            if (changed) {
                t.rustcore$updatePlayers(all);
                if (e instanceof ServerPlayer sp) {
                    if (moved == null) moved = new ArrayList<>();
                    moved.add(sp);
                }
                t.rustcore$lastSectionPos(now);
            }
            if (changed || e.needsSync || dm.inEntityTickingRange(now.chunk().toLong())) t.rustcore$serverEntity().sendChanges();
        }
        if (Threads.onRegionThread()) {
            if (moved != null) fl.movedPlayers.addAll(moved);
            return;
        }
        d.tracked.clear();
        if (moved != null) for (Object o : map.values()) ((TrackedAccess) o).rustcore$updatePlayers(moved);
    }

    /** Broadcasts players that changed section during region ticks to all tracker entries in the window. */
    static void showMoved(FreeLevel fl) {
        if (fl.movedPlayers.isEmpty()) return;
        List<ServerPlayer> moved = new ArrayList<>();
        for (ServerPlayer p; (p = fl.movedPlayers.poll()) != null; ) if (!moved.contains(p) && !p.isRemoved()) moved.add(p);
        if (moved.isEmpty()) return;
        Int2ObjectMap<?> map = ((ChunkMapAccess) fl.level.getChunkSource().chunkMap).rustcore$entityMap();
        for (Object o : map.values()) ((TrackedAccess) o).rustcore$updatePlayers(moved);
    }
}
