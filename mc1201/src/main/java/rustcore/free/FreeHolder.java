package rustcore.free;

/** Added to ServerLevel: its regions, or null when this level has none (mode off, debug world, not started yet, refused). */
public interface FreeHolder {
    FreeLevel rustcore$free();

    /** Makes the regions of this level (Server thread); writes nothing into the level yet. */
    FreeLevel rustcore$newFree();

    /**
     * Puts the forwarding objects of fl into the level's fields (scheduled ticks, entity tick list, random, neighbour updater), then the
     * level has regions. Server thread, between ticks or while the level is made.
     */
    void rustcore$install(FreeLevel fl);
}
