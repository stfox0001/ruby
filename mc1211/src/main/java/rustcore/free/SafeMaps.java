package rustcore.free;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMaps;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import rustcore.mixin.free.ChunkCacheAccess;
import rustcore.mixin.free.ChunkMapAccess;
import rustcore.mixin.free.DistanceAccess;
import rustcore.mixin.free.EntityLookupAccess;
import rustcore.mixin.free.EntityManagerAccess;
import rustcore.mixin.free.EntitySectionsAccess;
import rustcore.mixin.free.FreeServerLevelAccess;
import rustcore.mixin.free.TickingAccess;

/**
 * Part 1e (plan section 6, LEAF / safe map row): the maps of a level that several region threads read and change at once get safe
 * replacements with the same content, when the level is made. Region-owned data (entity sections, tick lists, chunks) keeps its
 * original maps; only the shared lookups change:
 * <ul>
 * <li>entity id and UUID lookup, known UUIDs: concurrent maps that answer a null UUID as the original (absent), not with an exception;
 * <li>entity section map and the sorted section ids walked by every entity search: synchronized map, concurrent sorted set;
 * <li>chunk visibility and load status of the entity manager: synchronized maps (only the Server thread changes them);
 * <li>the tracker map of ChunkMap: synchronized (walked only in the window);
 * <li>the ticking levels of the distance manager: synchronized (the chunk part changes them while regions read them);
 * <li>the navigating mobs of the level: a concurrent set;
 * <li>the parts of big mobs (dragonParts; on Forge all PartEntity parts): synchronized. Parts are added and removed when their mob starts
 * or ends tracking, on region threads and in the chunk part of the Server thread, while other regions look them up (getEntityOrPart).
 * On Forge every entity search also walks them (getPartEntities); it then walks a copy taken under the lock
 * (rustcore.mixin.free.forge.PartsMixin). Vanilla 1.20.1, and so Fabric, finds parts through the dragon itself and has no such walk.
 * </ul>
 * The server-wide loot random sequences are made safe by rustcore.mixin.free.RandomSequencesMixin.
 *
 * <p>A7, ServerCore (optimizations.ticking.chunk.broadcast): ChunkHolder.blockChanged and sectionLightChanged add the holder to
 * {@code servercore$requiresBroadcast}, a ReferenceLinkedOpenHashSet on ServerChunkCache, from region threads at once; only ServerCore's
 * redirect inside tickChunks reads it (broadcasts its ticking holders, then clears it), and free mode never calls tickChunks: its region
 * ticks broadcast all their ticking chunks the vanilla way (RegionTick.chunks). The set is replaced by a synchronized one with the same
 * content and order ({@link #broadcastSet}), and the window clears it ({@link FreeLevel#windowEnd}), so it neither breaks nor keeps
 * unloaded holders. -Druby.free.broadcastSet=off keeps ServerCore's own set.
 */
public final class SafeMaps {
    private SafeMaps() {}

    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    static final boolean BROADCAST_SET = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.broadcastSet", false));

    /** A7: a ReferenceLinkedOpenHashSet whose changes and reads take its lock; iteration only where nobody adds (the window). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static final class SyncRefSet extends it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet {
        SyncRefSet(java.util.Collection from) {
            super(Math.max(128, from.size()));
            for (Object o : from) super.add(o);
        }

        @Override
        public synchronized boolean add(Object k) {
            return super.add(k);
        }

        @Override
        public synchronized boolean remove(Object k) {
            return super.remove(k);
        }

        @Override
        public synchronized boolean contains(Object k) {
            return super.contains(k);
        }

        @Override
        public synchronized void clear() {
            super.clear();
        }

        @Override
        public synchronized int size() {
            return super.size();
        }

        @Override
        public synchronized boolean isEmpty() {
            return super.isEmpty();
        }
    }

    /** A7: puts a synchronized copy in place of ServerCore's broadcast set of this level; returns it, or null without ServerCore (or off). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static java.util.Set<?> broadcastSet(ServerLevel level) {
        if (!BROADCAST_SET) return null;
        return broadcastSet(level.getChunkSource(), level.dimension().identifier());
    }

    /** A7 without the level (rustcore.free.CompatTest): the replacement on this chunk cache; where names the level in the log. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static java.util.Set<?> broadcastSet(Object cache, Object where) {
        for (Class<?> c = cache.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (!f.getName().endsWith("requiresBroadcast") || java.lang.reflect.Modifier.isStatic(f.getModifiers())
                    || !f.getType().isAssignableFrom(SyncRefSet.class)) continue;
                try {
                    f.setAccessible(true);
                    Object old = f.get(cache);
                    if (old instanceof SyncRefSet s) return s;
                    SyncRefSet safe = new SyncRefSet(old == null ? java.util.List.of() : (java.util.Collection) old);
                    f.set(cache, safe);
                    LOG.info("[free] {}: ServerCore's {} made thread-safe and cleared in the window", where, f.getName());
                    return safe;
                } catch (ReflectiveOperationException | RuntimeException e) {
                    LOG.warn("[free] {}: could not replace ServerCore's {}: {}", where, f.getName(), e.toString());
                    return null;
                }
            }
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static void install(ServerLevel level) {
        EntityManagerAccess m = (EntityManagerAccess) ((FreeServerLevelAccess) level).rustcore$entityManager();
        Set<UUID> uuids = java.util.Collections.newSetFromMap(new NullKeyMap<>());
        uuids.addAll(m.rustcore$knownUuids());
        m.rustcore$setKnownUuids(uuids);
        Long2ObjectMap visibility = Long2ObjectMaps.synchronize(new Long2ObjectOpenHashMap(m.rustcore$chunkVisibility()));
        visibility.defaultReturnValue(m.rustcore$chunkVisibility().defaultReturnValue());
        m.rustcore$setChunkVisibility(visibility);
        Long2ObjectMap statuses = Long2ObjectMaps.synchronize(new Long2ObjectOpenHashMap(m.rustcore$chunkLoadStatuses()));
        statuses.defaultReturnValue(m.rustcore$chunkLoadStatuses().defaultReturnValue());
        m.rustcore$setChunkLoadStatuses(statuses);
        EntitySectionsAccess s = (EntitySectionsAccess) m.rustcore$sections();
        s.rustcore$setVisibility(visibility);
        s.rustcore$setSections(Long2ObjectMaps.synchronize(new Long2ObjectOpenHashMap(s.rustcore$sections())));
        s.rustcore$setSectionIds(new SafeLongSortedSet(s.rustcore$sectionIds()));
        EntityLookupAccess l = (EntityLookupAccess) m.rustcore$lookup();
        l.rustcore$setById(new SafeIntMap<>((Map) l.rustcore$byId()));
        l.rustcore$setByUuid(new NullKeyMap<>((Map) l.rustcore$byUuid()));

        ChunkMapAccess map = (ChunkMapAccess) level.getChunkSource().chunkMap;
        Int2ObjectMap tracked = Int2ObjectMaps.synchronize(new Int2ObjectOpenHashMap(map.rustcore$entityMap()));
        map.rustcore$setEntityMap(tracked);
        TickingAccess ticking = (TickingAccess) ((DistanceAccess) ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager()).rustcore$tickingTracker();
        Long2ByteMap levels = Long2ByteMaps.synchronize(new Long2ByteOpenHashMap(ticking.rustcore$chunks()));
        levels.defaultReturnValue(ticking.rustcore$chunks().defaultReturnValue());
        ticking.rustcore$setChunks(levels);

        FreeServerLevelAccess sl = (FreeServerLevelAccess) level;
        Set<Mob> mobs = ConcurrentHashMap.newKeySet();
        mobs.addAll(sl.rustcore$navigatingMobs());
        sl.rustcore$setNavigatingMobs(mobs);
        sl.rustcore$setDragonParts(Int2ObjectMaps.synchronize(new Int2ObjectOpenHashMap(sl.rustcore$dragonParts())));
    }

    /** What getPartEntities / getDragonParts return in free mode: a copy, taken under the lock of the synchronized map. */
    public static java.util.Collection<?> parts(Object level) {
        Int2ObjectMap<?> map = ((FreeServerLevelAccess) level).rustcore$dragonParts();
        if (map.isEmpty()) return java.util.List.of();
        synchronized (map) {
            return new java.util.ArrayList<>(map.values());
        }
    }
}
