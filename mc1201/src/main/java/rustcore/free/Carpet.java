package rustcore.free;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.server.MinecraftServer;

/**
 * Carpet (fabric-carpet 1.4.112) in free mode: what its hooks in ServerChunkCache.tickChunks and ServerLevel.tick decide is decided for the
 * region ticks too, which run that work in place of the original methods. Found by reflection; without Carpet everything here is off.
 *
 * <p>K1, /tick freeze (ServerTickRateManager.runsNormally false): Carpet then skips the level's tickTime, scheduled block and fluid ticks
 * and block events (ServerLevel_tickMixin), and turns tickChunks into "broadcast the ticking chunks" (ServerChunkCache_tickMixin: no
 * mob cap, no spawning, no random ticks, no inhabited time, no custom spawners). Entities and block entities test the freeze themselves.
 * {@link #runsNormally} is sampled once per server tick in lockstep, otherwise once per region tick; RegionTick then does the same, and the region clock holds (Clock.hold).
 * -Druby.free.carpetFreeze=off.
 *
 * <p>K2, /spawn tracking (SpawnReporter): Carpet fills chunkCounts and starts a cycle (local_spawns, first_chunk_marker,
 * overall_spawn_ticks) in tickChunks before the chunks spawn (setupTracking), counts in spawnForChunk (checkSpawns, registerSpawn) and
 * ends the cycle when tickChunks returns (onFinishSpawnWorldCycle). Free mode never calls tickChunks, so checkSpawns met a missing
 * chunkCounts entry (NullPointerException in the region tick after /spawn tracking start), and regions of all levels wrote the same
 * static maps at once. A diagnostic whose numbers have no exact meaning with several regions, so the cheapest safe form:
 * {@link #spawnWindow} does Carpet's setup (chunk count of the whole level) and the end of the last cycle per level in the window, each
 * level keeps its own cycle maps, and while tracking runs a region's chunk part takes the STOP at its first spawnForChunk (RegionTick.chunks;
 * the STOP is in the Gate's graph, a plain lock was not) and puts its level's cycle maps into the statics before each call
 * ({@link #enterSpawn}). While frozen, Carpet still ends a cycle at the end of every tickChunks with the map set up last (any level, never
 * cleared) and the game time then; {@link #spawnWindow} does the same. With one region of one level the numbers are Carpet's. Without
 * tracking: one static read per spawnForChunk. -Druby.free.carpetSpawnTracking=off.
 *
 * <p>K3, lagFreeSpawning: Level.precookedMobs (a HashMap Carpet adds to Level) keeps one entity per type that spawn attempts reuse
 * (getMobForSpawn takes it, a spawn removes it). Region threads spawn in one level at once, so they shared that map and its entities.
 * {@link #levelMade} puts a {@link RegionMap} in its place: during a region tick of this level every call goes to the region's own map,
 * elsewhere to the original one. Each region then has the cache a level has without rustcore (one region: the same). Without Carpet the
 * field is not there. -Druby.free.carpetPrecooked=off.
 */
public final class Carpet {
    private Carpet() {}

    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    /** (Object server) boolean: getTickRateManager().runsNormally(), or null without Carpet / switched off. */
    private static final MethodHandle RUNS_NORMALLY = FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.carpetFreeze", false)) ? null : runsNormallyHandle();

    private static MethodHandle runsNormallyHandle() {
        try {
            ClassLoader l = MinecraftServer.class.getClassLoader();
            Class<?> server = Class.forName("carpet.fakes.MinecraftServerInterface", false, l);
            if (!server.isAssignableFrom(MinecraftServer.class)) return null;
            java.lang.reflect.Method get = server.getMethod("getTickRateManager");
            java.lang.reflect.Method runs = get.getReturnType().getMethod("runsNormally");
            if (runs.getReturnType() != boolean.class) return null;
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            // runsNormally is declared on TickRateManager, the superclass of the ServerTickRateManager getTickRateManager returns:
            // filterReturnValue needs the filter to take exactly that return type.
            MethodHandle filter = lookup.unreflect(runs).asType(MethodType.methodType(boolean.class, get.getReturnType()));
            MethodHandle h = MethodHandles.filterReturnValue(lookup.unreflect(get), filter);
            LOG.info("[free] Carpet: /tick freeze is honoured by the region ticks");
            return h.asType(MethodType.methodType(boolean.class, Object.class));
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.warn("[free] Carpet: cannot read its tick rate manager ({}); region ticks ignore /tick freeze", e.toString());
            return null;
        }
    }

    /** K1: false while /tick freeze holds the game. 1.20.6: the tick rate manager is vanilla (Carpet uses it too), so no Carpet needed. */
    public static boolean runsNormally(net.minecraft.server.level.ServerLevel level) {
        if (!FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.carpetFreeze", false))) return level.tickRateManager().runsNormally();
        if (RUNS_NORMALLY == null) return true;
        try {
            return (boolean) RUNS_NORMALLY.invokeExact((Object) level.getServer());
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    // K2.
    /** Carpet's local_spawns as setupTracking leaves it: the cycle map set up last in any level; never cleared. Server thread. */
    private static java.util.HashMap<Object, Object> lastCycle;
    private static final java.lang.reflect.Field TRACK, CHUNK_COUNTS, LOCAL, FIRST, TRIES, OVERALL, FULL, SUCC, FAIL, SPAWNS;
    static final boolean SPAWN_TRACKING;

    static {
        java.lang.reflect.Field[] f = new java.lang.reflect.Field[10];
        boolean ok = false;
        if (!FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.carpetSpawnTracking", false))) {
            try {
                Class<?> r = Class.forName("carpet.utils.SpawnReporter", false, MinecraftServer.class.getClassLoader());
                String[] names = {"track_spawns", "chunkCounts", "local_spawns", "first_chunk_marker", "spawn_tries", "overall_spawn_ticks",
                    "spawn_ticks_full", "spawn_ticks_succ", "spawn_ticks_fail", "spawn_ticks_spawns"};
                for (int i = 0; i < names.length; i++) {
                    f[i] = r.getField(names[i]);
                    if (!java.lang.reflect.Modifier.isStatic(f[i].getModifiers())) throw new NoSuchFieldException(names[i] + " is not static");
                }
                ok = f[0].getType() == Long.class;
                if (ok) LOG.info("[free] Carpet: /spawn tracking is set up per level in the window and counted under the STOP");
            } catch (ClassNotFoundException | LinkageError e) {
                ok = false;
            } catch (ReflectiveOperationException | RuntimeException e) {
                LOG.warn("[free] Carpet: SpawnReporter not as expected ({}); /spawn tracking is not adapted", e.toString());
                ok = false;
            }
        }
        SPAWN_TRACKING = ok;
        TRACK = f[0];
        CHUNK_COUNTS = f[1];
        LOCAL = f[2];
        FIRST = f[3];
        TRIES = f[4];
        OVERALL = f[5];
        FULL = f[6];
        SUCC = f[7];
        FAIL = f[8];
        SPAWNS = f[9];
    }

    private static Object get(java.lang.reflect.Field f) {
        try {
            return f.get(null);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void set(java.lang.reflect.Field f, Object v) {
        try {
            f.set(null, v);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** K2: SpawnReporter.track_spawns > 0 (Carpet's own test); false without Carpet. Any thread. */
    static boolean tracking() {
        if (!SPAWN_TRACKING) return false;
        Long t = (Long) get(TRACK);
        return t != null && t > 0L;
    }

    /** K2, setupTracking and onFinishSpawnWorldCycle of one level: Server thread, in the window, all regions held. */
    static void spawnWindow(FreeLevel fl, boolean runsNormally) {
        if (!SPAWN_TRACKING) return;
        net.minecraft.server.level.ServerLevel level = fl.level;
        endCycle(fl);
        // A frozen tick still ends the previous static cycle.
        if (!runsNormally) {
            if (lastCycle != null && tracking()) finish(level, lastCycle, level.getLevelData().getGameTime());
            return;
        }
        int chunks = 0;
        for (RegionData d : fl.all()) chunks += d.nearChunks;
        beginCycle(fl, chunks);
    }

    static void endCycle(FreeLevel fl) {
        if (fl.carpetLocal != null) {
            if (tracking()) finish(fl.level, fl.carpetLocal, fl.carpetTime);
            fl.carpetLocal = null;
            fl.carpetFirst = null;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static void beginCycle(FreeLevel fl, int chunks) {
        net.minecraft.server.level.ServerLevel level = fl.level;
        ((java.util.HashMap) get(CHUNK_COUNTS)).put(level.dimension(), chunks);
        if (!tracking()) return;
        fl.carpetLocal = new java.util.HashMap<>();
        fl.carpetFirst = new java.util.HashSet<>();
        fl.carpetTime = level.getLevelData().getGameTime();
        lastCycle = fl.carpetLocal;
        if (fl.synchronizedTicks()) {
            set(LOCAL, fl.carpetLocal);
            set(FIRST, fl.carpetFirst);
        }
        java.util.HashMap overall = (java.util.HashMap) get(OVERALL), tries = (java.util.HashMap) get(TRIES);
        for (net.minecraft.world.entity.MobCategory c : net.minecraft.world.entity.MobCategory.values()) {
            Object key = org.apache.commons.lang3.tuple.Pair.of(level.dimension(), c);
            Long was = (Long) overall.get(key);
            Integer n = (Integer) tries.get(c);
            if (was != null && n != null) overall.put(key, was + n);
        }
    }

    /** K2: onFinishSpawnWorldCycle for one level's cycle, with the game time of that cycle. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void finish(net.minecraft.server.level.ServerLevel level, java.util.HashMap<Object, Object> local, long time) {
        boolean persistent = time % 400L == 0L;
        java.util.HashMap tries = (java.util.HashMap) get(TRIES), full = (java.util.HashMap) get(FULL), succ = (java.util.HashMap) get(SUCC),
            fail = (java.util.HashMap) get(FAIL), spawns = (java.util.HashMap) get(SPAWNS);
        for (net.minecraft.world.entity.MobCategory c : net.minecraft.world.entity.MobCategory.values()) {
            Object key = org.apache.commons.lang3.tuple.Pair.of(level.dimension(), c);
            Integer n = (Integer) tries.get(c);
            if (n == null) continue;
            if (!local.containsKey(c)) {
                if (!c.isPersistent() || persistent) add(full, key, n);
            } else if ((Long) local.get(c) > 0L) {
                add(succ, key, n);
                add(spawns, key, (Long) local.get(c));
            } else {
                add(fail, key, n);
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void add(java.util.HashMap map, Object key, long n) {
        Long was = (Long) map.get(key);
        if (was != null) map.put(key, was + n);
    }

    /**
     * K2: under the STOP of the region's chunk part, before a spawnForChunk while tracking: this level's cycle maps go into Carpet's statics. A cycle that
     * began after the window (tracking started meanwhile) gets its maps here; a level without a chunk count yet gets the region's.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static void enterSpawn(FreeLevel fl, RegionData d) {
        if (fl.carpetLocal == null) {
            fl.carpetLocal = new java.util.HashMap<>();
            fl.carpetFirst = new java.util.HashSet<>();
            fl.carpetTime = d.region.clock().shown();
        }
        ((java.util.HashMap) get(CHUNK_COUNTS)).putIfAbsent(fl.level.dimension(), d.nearChunks);
        set(LOCAL, fl.carpetLocal);
        set(FIRST, fl.carpetFirst);
    }

    // K3.
    private static final boolean PRECOOKED = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.carpetPrecooked", false));

    /** K3: when a ServerLevel is made (Optimod.levelMade): Carpet's precookedMobs becomes a RegionMap with the same content. */
    @SuppressWarnings("unchecked")
    static void levelMade(net.minecraft.server.level.ServerLevel level) {
        if (!PRECOOKED) return;
        for (java.lang.reflect.Field f : net.minecraft.world.level.Level.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType() != java.util.Map.class || !f.getName().contains("precookedMobs")) continue;
            try {
                f.setAccessible(true);
                Object now = f.get(level);
                if (now instanceof RegionMap || !(now instanceof java.util.Map<?, ?> base)) return;
                f.set(level, new RegionMap(level, (java.util.Map<Object, Object>) base));
                LOG.info("[free] Carpet: precookedMobs of {} kept per region", level.dimension().location());
            } catch (ReflectiveOperationException | RuntimeException e) {
                LOG.warn("[free] Carpet: cannot make precookedMobs of {} per region ({})", level.dimension().location(), e.toString());
            }
            return;
        }
    }

    /** K3: a map that is the current region's own map during a region tick of its level, and the original map elsewhere. */
    static final class RegionMap extends java.util.AbstractMap<Object, Object> {
        private final Object level;
        private final java.util.Map<Object, Object> base;

        RegionMap(Object level, java.util.Map<Object, Object> base) {
            this.level = level;
            this.base = base;
        }

        private java.util.Map<Object, Object> map() {
            RegionData d = RegionData.current();
            if (d == null || d.fl.level != level) return base;
            java.util.Map<Object, Object> m = d.precooked;
            if (m == null) d.precooked = m = new java.util.HashMap<>();
            return m;
        }

        @Override
        public boolean containsKey(Object k) {
            return map().containsKey(k);
        }

        @Override
        public Object get(Object k) {
            return map().get(k);
        }

        @Override
        public Object put(Object k, Object v) {
            return map().put(k, v);
        }

        @Override
        public Object remove(Object k) {
            return map().remove(k);
        }

        @Override
        public int size() {
            return map().size();
        }

        @Override
        public void clear() {
            map().clear();
        }

        @Override
        public java.util.Set<Entry<Object, Object>> entrySet() {
            return map().entrySet();
        }
    }
}
