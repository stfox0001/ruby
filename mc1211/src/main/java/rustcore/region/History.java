package rustcore.region;

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;

/** What one level remembers from phase to phase. Groups are known by the entity id of a player, since numbers change. */
final class History {
    private static final int WINDOW = 20, JOINED = 40;
    /** This many stops for something of the other region in one window are too many. */
    private static final int CONFLICTS = 20;

    private final Long2LongOpenHashMap joined = new Long2LongOpenHashMap(), strips = new Long2LongOpenHashMap(), conflicts = new Long2LongOpenHashMap();
    /** Time of each region in the last phase, so that the longest can start first. */
    final Int2LongOpenHashMap cost = new Int2LongOpenHashMap();
    private long nanos;
    private int phases;

    boolean joined(long pair, long now) {
        return joined.get(pair) > now;
    }

    void strip(long pair, long time) {
        strips.addTo(pair, time);
    }

    void conflict(long pair, int times) {
        conflicts.addTo(pair, times);
    }

    /** Joins two regions for a while when their border costs more than 5 % of all entities, or when they disturb each other. Returns how many. */
    int end(long entityNanos, long now) {
        nanos += entityNanos;
        if (++phases < WINDOW) return 0;
        joined.long2LongEntrySet().removeIf(e -> e.getLongValue() <= now);
        int before = joined.size();
        for (Long2LongMap.Entry e : strips.long2LongEntrySet()) if (e.getLongValue() * 20 > nanos) joined.put(e.getLongKey(), now + JOINED);
        for (Long2LongMap.Entry e : conflicts.long2LongEntrySet()) if (e.getLongValue() >= CONFLICTS) joined.put(e.getLongKey(), now + JOINED);
        strips.clear();
        conflicts.clear();
        nanos = 0;
        phases = 0;
        return joined.size() - before;
    }
}
