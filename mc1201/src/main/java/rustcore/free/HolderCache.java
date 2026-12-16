package rustcore.free;

import net.minecraft.server.level.ChunkHolder;
import rustcore.mixin.free.ChunkMapAccess;

/**
 * A5b: the last 4 chunk holders a region thread looked up in Threads.chunk / chunkNow, valid while ChunkMap.visibleChunkMap is the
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

    private final long[] pos = new long[4];
    private final ChunkHolder[] holders = new ChunkHolder[4];
    private Object forMap;
    private int next;
    /** Counters for the report (Threads.chunk and chunkNow calls, and of those the cache hits); written by the owner thread only. */
    long calls, hits;

    ChunkHolder get(ChunkMapAccess map, long p) {
        Object m = map.rustcore$visibleMap();
        if (m == forMap) {
            for (int i = 0; i < 4; i++) {
                ChunkHolder h = holders[i];
                if (h != null && pos[i] == p) {
                    hits++;
                    return CHECK ? check(map, m, p, h) : h;
                }
            }
        }
        ChunkHolder h = map.rustcore$visible(p);
        // Kept only if the map read before the lookup is still the one in the field: then the lookup read that map (a replaced map
        // never comes back, every promotion is a new object).
        if (h != null && map.rustcore$visibleMap() == m) {
            if (m != forMap) {
                java.util.Arrays.fill(holders, null);
                forMap = m;
                next = 0;
            }
            pos[next] = p;
            holders[next] = h;
            next = (next + 1) & 3;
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
     * visibleChunkMap clone and up to 4 holders until its next miss). On by default: emptied after every region tick (at most 4 more
     * misses per tick); only which lookups hit changes, never what they return.
     */
    static final boolean CLEAR = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.holderClear"), "on").trim());

    /** Owner thread: forgets the map and the holders (the counters stay). */
    void clear() {
        forMap = null;
        java.util.Arrays.fill(holders, null);
        next = 0;
    }

    static long wrong() {
        return WRONG.get();
    }
}
