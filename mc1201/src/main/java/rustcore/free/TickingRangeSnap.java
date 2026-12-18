package rustcore.free;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;

/** Lock-free snapshot of DistanceManager block/entity ticking ranges for region threads.
 * Rebuilt on the Server thread while all regions are parked so workers avoid unsynchronized ticking maps. */
public interface TickingRangeSnap {
    byte BLOCK_TICKING = 1;
    byte ENTITY_TICKING = 2;

    /** Publishes a new snapshot (Server thread only, while regions are parked). */
    void rustcore$setTickingSnap(Long2ByteOpenHashMap snap);

    /** Bumped on ticking-level changes (TickingTracker.setLevel and ChunkHolder.setTicketLevel) to trigger rebuilds. */
    final class Version {
        public static volatile long value;

        public static void bump() {
            value++;
        }

        private Version() {}
    }
}
