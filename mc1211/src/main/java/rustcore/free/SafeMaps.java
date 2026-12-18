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

/** Replaces shared level collections without changing their contents, preserving null UUID lookup and vanilla iteration order where
 * required.
 * Leave region-owned data in its original maps. Forge searches snapshot multipart data under its lock; ServerCore broadcasts retain order
 * and clear their synchronized set in the window. */
public final class SafeMaps {
    private SafeMaps() {}

    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    static final boolean BROADCAST_SET = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.broadcastSet", false));

    /** A ReferenceLinkedOpenHashSet whose changes and reads take its lock; iteration only where nobody adds (the window). */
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

    /** puts a synchronized copy in place of ServerCore's broadcast set of this level; returns it, or null without ServerCore (or off). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static java.util.Set<?> broadcastSet(ServerLevel level) {
        if (!BROADCAST_SET) return null;
        return broadcastSet(level.getChunkSource(), level.dimension().identifier());
    }

    /** Without a level (rustcore.free.CompatTest): the replacement on this chunk cache; where names the level in the log. */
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
        Int2ObjectMap<?> tracked = TrackerNear.install(map.rustcore$entityMap());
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
