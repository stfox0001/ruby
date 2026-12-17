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

/**
 * The entity tracker (ChunkMap.tick()) cut by region: at the start of the phase every tracker entry goes to the region that owns its
 * entity; each region then runs the original body for its own entries. Players that changed section are then shown to all entries,
 * as the original does after its first walk. Entries of VOID run at the end of the phase.
 */
final class RegionTracker {
    private RegionTracker() {}

    static void bucket(FreeLevel fl) {
        for (RegionData d : fl.all()) d.tracked.clear();
        ChunkMapAccess chunks = (ChunkMapAccess) fl.level.getChunkSource().chunkMap;
        // Stationary players can change view distance. Refresh once while all workers are parked.
        for (ServerPlayer player : chunks.rustcore$playerMap().getAllPlayers()) chunks.rustcore$updateChunkTracking(player);
        Int2ObjectMap<?> map = chunks.rustcore$entityMap();
        for (Object o : map.values()) owner(fl, ((TrackedAccess) o).rustcore$entity()).tracked.add(o);
    }

    /**
     * R14: with region threads an entry belongs to the region whose tick list has its entity (the one that ticks it), else to the region
     * of its position, as before.
     */
    static RegionData owner(FreeLevel fl, Entity e) {
        if (Global.THREADS) {
            RegionData z = ((FreeEntity) e).rustcore$zone();
            if (z != null && z.fl == fl) return z;
        }
        return fl.zoneOf(e);
    }

    /** R14: on a region thread the entry moves with its entity (FreeLevel.transfer, which already holds the target region). */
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
        // R14F: on a region thread walk a copy. A stopAll inside sendChanges (map data) can pause this walk while another region's
        // transfer enters d (Gate.breakCircle) and follow() changes d.tracked; entries that moved in meanwhile already ran this tick.
        for (Object o : own ? new ArrayList<>(d.tracked) : d.tracked) {
            TrackedAccess t = (TrackedAccess) o;
            Entity e = t.rustcore$entity();
            // Gone from tracking since the phase began: the original would not see it any more.
            if (map.get(e.getId()) != o) continue;
            // R14: an entity listed by another region is ticked by that region's thread; its entry is not ours to run.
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
            // Part 1e: the entries stay until the window buckets them again (a region may tick more than once between windows), and
            // all entries of the level, which belong to other regions, see the moved players in the window.
            if (moved != null) fl.movedPlayers.addAll(moved);
            return;
        }
        d.tracked.clear();
        if (moved != null) for (Object o : map.values()) ((TrackedAccess) o).rustcore$updatePlayers(moved);
    }

    /** Part 1e, in the window: players that changed section in a region tick are shown to all tracker entries, as the original does. */
    static void showMoved(FreeLevel fl) {
        if (fl.movedPlayers.isEmpty()) return;
        List<ServerPlayer> moved = new ArrayList<>();
        for (ServerPlayer p; (p = fl.movedPlayers.poll()) != null; ) if (!moved.contains(p) && !p.isRemoved()) moved.add(p);
        if (moved.isEmpty()) return;
        Int2ObjectMap<?> map = ((ChunkMapAccess) fl.level.getChunkSource().chunkMap).rustcore$entityMap();
        for (Object o : map.values()) ((TrackedAccess) o).rustcore$updatePlayers(moved);
    }
}
