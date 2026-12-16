package rustcore.free;

import net.minecraft.server.level.ChunkHolder;

/**
 * Part 1e, what the window's {@link FreeLevel} eligible() saw for one region: every position of the region's chunk lists in the order it
 * walked them (the order RegionTick.chunks walks chunksView), the holder getVisibleChunkIfPresent gave (may be null) and whether the chunk
 * may tick (the bit that went into RegionData.eligible). Written by the Server thread in the window (regions parked) into the spare copy,
 * then published through RegionData.chunkSnap.
 *
 * <p>A region uses an entry only while its own walk meets the same position at the same index, and the holder only while ChunkMap's
 * visibleChunkMap is still the object {@link #map} (vanilla never edits that map in place; promoteChunkMap replaces it with a clone), so
 * the holder is exactly what getVisibleChunkIfPresent would return. getTickingChunk is still read at region time.
 */
final class ChunkSnap {
    long[] pos = new long[64];
    ChunkHolder[] holders = new ChunkHolder[64];
    boolean[] near = new boolean[64];
    int n;
    /** visibleChunkMap when the holders were read; null when it changed meanwhile (then the holders are not used). */
    Object map;

    /** The fill before this one, so end() can drop its holders beyond the new end. */
    private int last;

    void begin(Object map) {
        this.map = map;
        last = n;
        n = 0;
    }

    void add(long p, ChunkHolder h, boolean e) {
        if (n == pos.length) {
            int c = n * 2;
            pos = java.util.Arrays.copyOf(pos, c);
            holders = java.util.Arrays.copyOf(holders, c);
            near = java.util.Arrays.copyOf(near, c);
        }
        pos[n] = p;
        holders[n] = h;
        near[n] = e;
        n++;
    }

    /** After the fill: no stale holders kept alive past n; the holders are valid only if visibleChunkMap is still the same object. */
    void end(Object mapNow) {
        if (mapNow != map) map = null;
        if (last > n) java.util.Arrays.fill(holders, n, last, null);
    }
}
