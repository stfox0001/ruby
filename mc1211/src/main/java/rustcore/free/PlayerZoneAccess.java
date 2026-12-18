package rustcore.free;

/** One-entry owner cache attached to a ServerPlayer, not to other entities or the connection. */
public interface PlayerZoneAccess {
    /** Holds no owner map, so idle players never retain obsolete maps. */
    record Entry(long section, long generation, RegionData zone) {}

    Entry rustcore$playerZone();

    void rustcore$playerZone(Entry entry);
}
