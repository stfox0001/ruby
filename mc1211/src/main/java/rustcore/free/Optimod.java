package rustcore.free;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.lang.reflect.Field;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import org.slf4j.Logger;
import rustcore.mixin.free.FreeServerLevelAccess;

/** Adapters for optimisation mods in free mode. Nothing happens without the mods. */
public final class Optimod {
    private static final Logger LOG = LogUtils.getLogger();

    private Optimod() {}

    /**
     * Item 5, inactive navigations of Canary / Radium / Lithium (mixin.entity.inactive_navigations). Called when a ServerLevel is made,
     * after their constructor hook (rustcore.mixin.free.NavigationsMixin has a higher priority):
     * <ul>
     * <li>they replace navigatingMobs with a plain ReferenceOpenHashSet in their constructor hook; if that ran after SafeMaps.install,
     * the concurrent set is put back (same content);
     * <li>their activeNavigations set (ReferenceOpenHashSet, changed whenever a mob gets or drops a path, so on every region thread)
     * becomes a SyncRefSet with the same content.
     * </ul>
     * Their rule itself stays: on a region thread rustcore's sendBlockUpdated walks only the navigating mobs of its own region and
     * recomputes those whose shouldRecomputePath is true, which is false for every mob the mods count as inactive (no path); on the
     * Server thread their own code walks activeNavigations.
     */
    public static void levelMade(ServerLevel level) {
        if (!Global.THREADS || FreeLevel.of(level) == null) return;
        FreeServerLevelAccess sl = (FreeServerLevelAccess) level;
        Set<Mob> mobs = sl.rustcore$navigatingMobs();
        if (!(mobs instanceof ConcurrentHashMap.KeySetView)) {
            Set<Mob> safe = ConcurrentHashMap.newKeySet();
            safe.addAll(mobs);
            sl.rustcore$setNavigatingMobs(safe);
            LOG.info("ruby: navigatingMobs of {} was replaced by another mod ({}); made concurrent again", level.dimension().identifier(), mobs.getClass().getName());
        }
        lithiumFamily(level);
        movementTrackers(level);
        LithiumShared.levelMade(level);
        randomPos(level);
        Carpet.levelMade(level);
        Field f = activeNavigations();
        if (f == null) return;
        try {
            Object now = f.get(level);
            if (now instanceof SyncRefSet) return;
            if (!(now instanceof ReferenceOpenHashSet<?> set)) {
                LOG.warn("ruby: activeNavigations of {} is {}, left as is", level.dimension().identifier(), now == null ? null : now.getClass().getName());
                return;
            }
            f.set(level, new SyncRefSet<>(set));
            LOG.info("ruby: Lithium-family activeNavigations of {} made safe for region threads", level.dimension().identifier());
        } catch (IllegalAccessException e) {
            LOG.warn("ruby: cannot replace activeNavigations of {}", level.dimension().identifier(), e);
        }
    }

    /** T8: calls WorldBorderListenerOnce.onAreaReplaced(border) of Lithium's listener (rustcore.mixin.free.BorderListenersMixin). */
    public static void borderReplaced(Object listener, Object border) {
        try {
            REPLACED.get(listener.getClass()).invoke(listener, border);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable c = e.getCause();
            if (c instanceof RuntimeException r) throw r;
            if (c instanceof Error er) throw er;
            throw new IllegalStateException(c);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final ClassValue<java.lang.reflect.Method> REPLACED = new ClassValue<>() {
        @Override
        protected java.lang.reflect.Method computeValue(Class<?> c) {
            for (Class<?> i : c.getInterfaces()) {
                if (!i.getName().endsWith(".WorldBorderListenerOnce")) continue;
                for (java.lang.reflect.Method m : i.getMethods()) if (m.getName().equals("onAreaReplaced") && m.getParameterCount() == 1) return m;
            }
            for (java.lang.reflect.Method m : c.getMethods()) if (m.getName().equals("onAreaReplaced") && m.getParameterCount() == 1) { m.setAccessible(true); return m; }
            throw new IllegalStateException("no onAreaReplaced on " + c.getName());
        }
    };

    /**
     * T7: Lithium's entity movement trackers (util.entity_movement_tracking) are shared through one Object2ReferenceOpenHashMap per entity
     * section storage, sectionEntityMovementTrackers, which hoppers on every region thread fill at once (deduplicate) and empty (remove).
     * It becomes a map with the same content whose methods take its lock.
     */
    private static void movementTrackers(ServerLevel level) {
        try {
            Object manager = fieldOfType(level, net.minecraft.world.level.entity.PersistentEntitySectionManager.class);
            Object storage = manager == null ? null : fieldOfType(manager, net.minecraft.world.level.entity.EntitySectionStorage.class);
            if (storage == null) return;
            Field f;
            try {
                f = storage.getClass().getDeclaredField("sectionEntityMovementTrackers");
            } catch (NoSuchFieldException e) {
                return; // no Lithium entity movement tracking
            }
            f.setAccessible(true);
            Object now = f.get(storage);
            if (now instanceof SyncObject2RefMap) return;
            if (!(now instanceof it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap<?, ?> map)) {
                LOG.warn("ruby: sectionEntityMovementTrackers of {} is {}, left as is", level.dimension().identifier(), now == null ? null : now.getClass().getName());
                return;
            }
            f.set(storage, new SyncObject2RefMap<>(map));
            LOG.info("ruby: Lithium entity movement trackers of {} made safe for region threads", level.dimension().identifier());
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.warn("ruby: cannot adapt Lithium's entity movement trackers of {}", level.dimension().identifier(), e);
        }
    }

    /**
     * CDR1: Lithium-family alloc.chunk_random (Lithium, Harium, Canary, Radium) keeps one MutableBlockPos per level,
     * randomPosInChunkCachedPos: tickChunk's random tick positions are written into it and read back. Region threads tick chunks of
     * one level at once, so one thread read another's position, and LevelChunkSection.getBlockState got coordinates outside its
     * section (ArrayIndexOutOfBoundsException in SimpleBitStorage, cdr pack). The field becomes a ThreadPos with the same coordinates:
     * the mod's rule (no new BlockPos per random tick) stays, each thread has its own coordinates.
     */
    private static void randomPos(ServerLevel level) {
        for (Class<?> c = level.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType() != net.minecraft.core.BlockPos.MutableBlockPos.class) continue;
                if (!f.getName().contains("randomPosInChunk")) continue;
                try {
                    f.setAccessible(true);
                    Object now = f.get(level);
                    if (now instanceof ThreadPos || !(now instanceof net.minecraft.core.BlockPos.MutableBlockPos pos)) continue;
                    f.set(level, new ThreadPos(pos));
                    LOG.info("ruby: {} of {} made per thread for region threads", f.getName(), level.dimension().identifier());
                } catch (ReflectiveOperationException | RuntimeException e) {
                    LOG.warn("ruby: cannot make {} of {} per thread", f.getName(), level.dimension().identifier(), e);
                }
            }
        }
    }

    private static volatile boolean familyLogged;

    /**
     * Item 3 (main's decision B): rustcore no longer switches any Lithium-family mixin off; each one it used to switch off is checked
     * here once and named in the log with how free mode handles it.
     * <ul>
     * <li>alloc.chunk_ticking and Canary's chunk.replace_streams.servercore_compat hook ServerChunkCache.tickChunks, which free mode never
     * calls (regions run RegionTick.chunks, which builds its own list and runs the same broadcast loop): inactive, nothing lost.
     * <li>world.chunk_access caches chunks in fields of ServerChunkCache; region threads never reach its getChunk body
     * (RegionChunkMixin cancels at HEAD), so the cache stays Server-thread only. That holds only while ServerChunkCache.mainThread is the
     * Server thread: checked here, with a crash and a clear message otherwise.
     * <li>util.world_border_listener: its listener map is locked by BorderListenersMixin (both Lithium and Canary class names).
     * </ul>
     */
    private static void lithiumFamily(ServerLevel level) {
        net.minecraft.server.level.ServerChunkCache cache = level.getChunkSource();
        boolean ticking = declares(net.minecraft.server.level.ServerChunkCache.class, "cachedChunkList");
        boolean access = declares(net.minecraft.server.level.ServerChunkCache.class, "cacheKeys");
        boolean streams = false;
        for (java.lang.reflect.Method m : net.minecraft.server.level.ServerChunkCache.class.getDeclaredMethods()) if (m.getName().contains("replaceStreams")) streams = true;
        boolean border = present("me.jellysquid.mods.lithium.common.world.listeners.WorldBorderListenerOnceMulti")
                || present("net.caffeinemc.mods.lithium.common.world.listeners.WorldBorderPositionListenerMulti")
                || present("com.abdelaziz.canary.common.world.listeners.WorldBorderListenerOnceMulti");
        if (access) {
            Thread main = null;
            try {
                for (Field f : net.minecraft.server.level.ServerChunkCache.class.getDeclaredFields()) {
                    if (f.getType() == Thread.class && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        main = (Thread) f.get(cache);
                        break;
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                LOG.warn("ruby: cannot read ServerChunkCache.mainThread of {}", level.dimension().identifier(), e);
            }
            Thread server = level.getServer().getRunningThread();
            if (main != null && main != server) {
                throw new IllegalStateException("ruby regions detected ServerChunkCache.mainThread of " + level.dimension().identifier() + " is " + main.getName()
                        + ", which differs from the server thread and would share Lithium's chunk_access cache across threads. "
                        + "Start with -Druby.regions=off or remove the mod that changes mainThread.");
            }
        }
        if (familyLogged) return;
        familyLogged = true;
        if (ticking) LOG.info("ruby: Lithium-family mixin.alloc.chunk_ticking kept; inactive in free mode (regions build their own chunk lists), no effect on gameplay");
        if (streams) LOG.info("ruby: Canary mixin.chunk.replace_streams.servercore_compat kept; inactive in free mode (RegionTick.chunks runs the same broadcast loop)");
        if (access) LOG.info("ruby: Lithium-family mixin.world.chunk_access kept; region threads read chunks from their holders, the mod's chunk cache stays on the Server thread");
        if (border) LOG.info("ruby: Lithium-family mixin.util.world_border_listener kept; its listener map is locked for region threads (add and 8 callbacks)");
    }

    private static boolean declares(Class<?> c, String field) {
        try {
            c.getDeclaredField(field);
            return true;
        } catch (NoSuchFieldException e) {
            return false;
        }
    }

    private static boolean present(String name) {
        try {
            Class.forName(name, false, Optimod.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    private static Object fieldOfType(Object o, Class<?> type) throws IllegalAccessException {
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || !type.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                return f.get(o);
            }
        }
        return null;
    }

    private static volatile boolean looked;
    private static Field active;

    private static Field activeNavigations() {
        if (!looked) {
            synchronized (Optimod.class) {
                if (!looked) {
                    try {
                        Field f = ServerLevel.class.getDeclaredField("activeNavigations");
                        if (f.getType().isAssignableFrom(SyncRefSet.class)) {
                            f.setAccessible(true);
                            active = f;
                        } else {
                            LOG.warn("ruby: ServerLevel.activeNavigations has type {}, not adapted", f.getType().getName());
                        }
                    } catch (NoSuchFieldException e) {
                        // No Lithium-family mod with inactive navigations.
                    } catch (RuntimeException e) {
                        LOG.warn("ruby: cannot open ServerLevel.activeNavigations", e);
                    }
                    looked = true;
                }
            }
        }
        return active;
    }
}
