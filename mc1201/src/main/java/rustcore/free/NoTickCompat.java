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
 * C2ME notickvd (view distance beyond the simulation distance) in free mode. Its two hooks inside ServerChunkCache.tickChunks never run
 * there (regions tick their own chunks), so what they do is done here, only while the module's mixins are applied:
 * <ul>
 * <li>C1, includeAccessibleChunks: tickChunks' chunk list takes every holder with a FULL chunk, not only the ticking ones, so the block
 * and light changes C2ME records on no-tick chunks (MixinChunkHolder) are broadcast with the others. {@link #BROADCAST}: RegionTick adds
 * those holders of its land to its list as not eligible (isNaturalSpawningAllowed is false for them, as in the original, so they are
 * only broadcast). Not with ServerCore's broadcast mixin: its own loop broadcasts only ticking holders, so the pack without rustcore
 * keeps those changes back too. -Druby.free.noTickBroadcast=off.
 * <li>C2, redirectIterateEntities: the mob cap's entities leave out those standing in no-tick-only chunks
 * ({@code IChunkTicketManager.getNoTickOnlyChunks}, null: none left out). {@link #noTickOnly}: the window's count for the mob cap does the
 * same (FreeLevel.countEntities). -Druby.free.noTickMobCap=off.
 * </ul>
 * Without C2ME (or with its notickvd module off) both are off and cost nothing.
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

    /** C1: the FULL chunk of a holder that has no ticking chunk, as C2ME's includeAccessibleChunks gives it, or null. */
    static LevelChunk accessible(ChunkHolder h) {
        return h.getFullChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).left().orElse(null);
    }

    /** C2: the no-tick-only chunks of the level now, or null when nothing is left out (C2ME answers null, or not active). Server thread. */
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
