package rustcore.free;

import net.minecraft.server.level.ChunkHolder;

/** Snapshot of a region's chunk positions, holders, and eligibility built on the Server thread
 * during the window. Holders remain valid only while ChunkMap.visibleChunkMap matches {@link #map}. */
final class ChunkSnap {
    long[] pos = new long[64];
    ChunkHolder[] holders = new ChunkHolder[64];
    boolean[] near = new boolean[64];
    int n;
    Object map;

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

    /** Clears stale holder references past n and invalidates {@link #map} if visibleChunkMap changed. */
    void end(Object mapNow) {
        if (mapNow != map) map = null;
        if (last > n) java.util.Arrays.fill(holders, n, last, null);
    }
}
