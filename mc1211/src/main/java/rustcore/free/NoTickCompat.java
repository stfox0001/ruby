package rustcore.free;

import it.unimi.dsi.fastutil.longs.LongSet;
import java.lang.reflect.Method;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import rustcore.mixin.free.ChunkCacheAccess;

/**
 * C2ME notickvd (view distance beyond the simulation distance) in free mode. Regions tick their own chunks, so its two hooks in
 * ServerChunkCache.tickChunks never run and their work is done here: broadcasting changes of no-tick chunks ({@link #BROADCAST}) and
 * leaving entities in no-tick-only chunks out of the mob cap ({@link #noTickOnly}). Off without C2ME or its notickvd module.
 */
final class NoTickCompat {
    private NoTickCompat() {}

    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    private static final boolean APPLIED = applied();
    private static final boolean SERVERCORE_BROADCAST = serverCoreBroadcast();
    static final boolean BROADCAST = APPLIED && !SERVERCORE_BROADCAST && !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.noTickBroadcast", false));
    private static final Method NO_TICK_ONLY = APPLIED && !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.noTickMobCap", false)) ? noTickOnlyMethod() : null;

    static {
        if (APPLIED) {
            LOG.info("[free] C2ME notickvd: no-tick chunks broadcast by their region {}, mob cap without no-tick-only chunks {}",
                BROADCAST ? "on" : SERVERCORE_BROADCAST ? "off (ServerCore's broadcast mixin broadcasts ticking chunks only)" : "off (switched off)",
                NO_TICK_ONLY != null ? "on" : "off");
        }
    }

    private static boolean applied() {
        try {
            Class<?> i = Class.forName("com.ishland.c2me.notickvd.common.IChunkHolder", false, ChunkHolder.class.getClassLoader());
            return i.isAssignableFrom(ChunkHolder.class);
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    private static boolean serverCoreBroadcast() {
        for (java.lang.reflect.Field f : ServerChunkCache.class.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) && f.getName().endsWith("requiresBroadcast")) return true;
        }
        return false;
    }

    private static Method noTickOnlyMethod() {
        try {
            Class<?> i = Class.forName("com.ishland.c2me.notickvd.common.IChunkTicketManager", false, ChunkHolder.class.getClassLoader());
            if (!i.isAssignableFrom(DistanceManager.class)) return null;
            Method m = i.getMethod("getNoTickOnlyChunks");
            return LongSet.class.isAssignableFrom(m.getReturnType()) ? m : null;
        } catch (ReflectiveOperationException | LinkageError e) {
            LOG.warn("[free] C2ME notickvd: getNoTickOnlyChunks not found ({}); the mob cap counts all entities", e.toString());
            return null;
        }
    }

    /** The FULL chunk of a holder that has no ticking chunk, as C2ME's includeAccessibleChunks gives it, or null. */
    static LevelChunk accessible(ChunkHolder h) {
        return h.getFullChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).orElse(null);
    }

    /** The no-tick-only chunks of the level now, or null when nothing is left out (C2ME answers null, or not active). Server thread. */
    static LongSet noTickOnly(ServerLevel level) {
        if (NO_TICK_ONLY == null) return null;
        try {
            return (LongSet) NO_TICK_ONLY.invoke(((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager());
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable c = e.getCause();
            if (c instanceof RuntimeException r) throw r;
            if (c instanceof Error er) throw er;
            throw new IllegalStateException(c);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
