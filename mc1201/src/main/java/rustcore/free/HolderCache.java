package rustcore.free;

import net.minecraft.server.level.ChunkHolder;
import rustcore.mixin.free.ChunkMapAccess;

/** Per-thread 4-slot cache of ChunkHolders valid while ChunkMap.visibleChunkMap is unchanged
 * (vanilla replaces the map on promoteChunkMap rather than mutating it). Owner thread only. */
final class HolderCache {
    static final boolean ON = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.holderCache"), "on").trim());
    static final boolean CHECK = "on".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.holderCheck"), "off").trim());
    private static final java.util.concurrent.atomic.AtomicLong WRONG = new java.util.concurrent.atomic.AtomicLong();
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    private final long[] pos = new long[4];
    private final ChunkHolder[] holders = new ChunkHolder[4];
    private Object forMap;
    private int next;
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
        // Only cache if visibleChunkMap is still the same instance read before the lookup.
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
            LOG.warn("[free] holder cache: the holder cache gave another holder than getVisibleChunkIfPresent for the same map ({} vs {}); the fresh one is used", h, fresh, new IllegalStateException("holder cache"));
        return fresh;
    }

    static final boolean CLEAR = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.holderClear"), "on").trim());

    /** Clears cached map and holders on the owner thread (counters are preserved). */
    void clear() {
        forMap = null;
        java.util.Arrays.fill(holders, null);
        next = 0;
    }

    static long wrong() {
        return WRONG.get();
    }
}
