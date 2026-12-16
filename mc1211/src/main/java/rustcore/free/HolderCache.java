package rustcore.free;

import net.minecraft.server.level.ChunkHolder;
import rustcore.mixin.free.ChunkMapAccess;

/**
 * A5b: chunk holders a region thread looked up in Threads.chunk / chunkNow, one per cell of an 8 x 8 chunk grid (a crowd spread over
 * 3 x 3 chunks pushed each other out of the 4 entries this had, and with C2ME a miss takes its lock), valid while ChunkMap.visibleChunkMap is the
 * same object. Vanilla never edits that map in place (promoteChunkMap puts a fresh clone in the field, ChunkSnap relies on the same), so
 * one map object gives one holder per position: a hit is what getVisibleChunkIfPresent returns now. Only holders are kept, never a
 * chunk: the chunk of the asked status is read from the holder on every call, so promotions and demotions are seen as before.
 * Only the owner thread uses it.
 */
final class HolderCache {
    /** -Druby.free.holderCache=off: every call looks the holder up as before. */
    static final boolean ON = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.holderCache"), "on").trim());
    /** -Druby.free.holderCheck=on: every hit is compared with a fresh lookup (debug; a difference is counted, logged once and the fresh one used). */
    static final boolean CHECK = "on".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.holderCheck"), "off").trim());
    private static final java.util.concurrent.atomic.AtomicLong WRONG = new java.util.concurrent.atomic.AtomicLong();
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    private final long[] pos = new long[64];
    private final ChunkHolder[] holders = new ChunkHolder[64];
    private Object forMap;
    /** Whether an entry was written since the last clear. */
    private boolean used;
    /** Counters for the report (Threads.chunk and chunkNow calls, and of those the cache hits); written by the owner thread only. */
    long calls, hits;

    /**
     * Where ChunkMap keeps visibleChunkMap, its only volatile map; -1 if that is not so. A hit then needs no cast to the mixin
     * interface and no interface call: with the interfaces of many mods on ChunkMap those cost more than the rest of the lookup.
     */
    private static final sun.misc.Unsafe U;
    private static final long VISIBLE;

    static {
        sun.misc.Unsafe unsafe = null;
        long at = -1;
        try {
            java.lang.reflect.Field own = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            own.setAccessible(true);
            unsafe = (sun.misc.Unsafe) own.get(null);
            int found = 0;
            for (java.lang.reflect.Field f : net.minecraft.server.level.ChunkMap.class.getDeclaredFields()) {
                int mod = f.getModifiers();
                if (java.lang.reflect.Modifier.isStatic(mod) || !java.lang.reflect.Modifier.isVolatile(mod)
                    || f.getType() != it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap.class) continue;
                found++;
                at = unsafe.objectFieldOffset(f);
            }
            if (found != 1) at = -1;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            at = -1;
        }
        U = unsafe;
        VISIBLE = at;
    }

    private static Object visible(net.minecraft.server.level.ChunkMap map) {
        return VISIBLE >= 0 ? U.getObjectVolatile(map, VISIBLE) : ((ChunkMapAccess) map).rustcore$visibleMap();
    }

    ChunkHolder get(net.minecraft.server.level.ChunkMap chunkMap, long p) {
        Object m = visible(chunkMap);
        // ChunkPos.pack: x in the low 32 bits, z in the high ones.
        int at = (int) (p & 7) | (int) (p >>> 32 & 7) << 3;
        if (m == forMap) {
            ChunkHolder h = holders[at];
            if (h != null && pos[at] == p) {
                hits++;
                return CHECK ? check((ChunkMapAccess) chunkMap, m, p, h) : h;
            }
        }
        ChunkMapAccess map = (ChunkMapAccess) chunkMap;
        ChunkHolder h = map.rustcore$visible(p);
        // Kept only if the map read before the lookup is still the one in the field: then the lookup read that map (a replaced map
        // never comes back, every promotion is a new object).
        if (h != null && map.rustcore$visibleMap() == m) {
            if (m != forMap) {
                java.util.Arrays.fill(holders, null);
                forMap = m;
            }
            pos[at] = p;
            holders[at] = h;
            used = true;
        }
        return h;
    }

    private ChunkHolder check(ChunkMapAccess map, Object m, long p, ChunkHolder h) {
        ChunkHolder fresh = map.rustcore$visible(p);
        if (fresh == h || map.rustcore$visibleMap() != m) return fresh;
        if (WRONG.getAndIncrement() == 0)
            LOG.warn("[free] A5: the holder cache gave another holder than getVisibleChunkIfPresent for the same map ({} vs {}); the fresh one is used", h, fresh, new IllegalStateException("holder cache"));
        return fresh;
    }

    /**
     * -Druby.free.holderClear=off: the cache keeps its map and holders between region ticks (a thread that goes idle keeps one stale
     * visibleChunkMap clone and up to 64 holders until its next miss). On by default: emptied after every region tick (one more
     * miss per chunk and tick); only which lookups hit changes, never what they return.
     */
    static final boolean CLEAR = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.holderClear"), "on").trim());

    /** Owner thread: forgets the map and the holders (the counters stay). */
    void clear() {
        forMap = null;
        if (!used) return;
        java.util.Arrays.fill(holders, null);
        used = false;
    }

    static long wrong() {
        return WRONG.get();
    }
}
