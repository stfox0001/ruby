package rustcore.free;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;

/**
 * Snapshot of DistanceManager's block-ticking and entity-ticking ranges for region threads.
 * Built on the Server thread during the parked window (when all regions are stopped and DistanceManager
 * is quiescent), so region threads answer inBlockTickingRange / inEntityTickingRange with a single
 * lock-free read without touching C2ME's unsynchronized NoOPTickingMap or vanilla SimulationChunkTracker.
 */
public interface TickingRangeSnap {
    byte BLOCK_TICKING = 1;
    byte ENTITY_TICKING = 2;

    /** Publishes a new snapshot (only called on the Server thread while regions are parked). */
    void rustcore$setTickingSnap(Long2ByteOpenHashMap snap);
    void rustcore$setNearbySnap(it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<net.minecraft.util.TriState> snap);

    /**
     * Bumped whenever a ticking level can have changed: vanilla SimulationChunkTracker.setLevel, and ChunkHolder.setTicketLevel, which is
     * what C2ME's NoOPTickingMap reads instead (TickingVersionMixin). A window rebuilds the snapshot only when this or the loaded
     * chunks changed since the last one.
     */
    final class Version {
        public static volatile long value;

        public static void bump() {
            value++;
        }

        private Version() {}
    }
}
