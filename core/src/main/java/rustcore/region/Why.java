package rustcore.region;

/** Why a region stops the others. */
public enum Why {
    BLOCK, NEIGHBOUR, BLOCK_ENTITY, SCHEDULE, BLOCK_EVENT, EXPLOSION, ADD, REMOVE, SECTION, POI, RAID, SAVED, SCORE, ADVANCEMENT, LOOT, LAZY, EVERYONE, LOAD, TICKET, DIMENSION, PLAYER, TEST,
    /** Free regions with cells: a cell changes lists of its own region (ticks, block events, tickers, entities); the other cells stand still. */
    LIST,
    // From here on something of another region is touched.
    CHUNK, SEARCH, HURT, MOVE, RIDE, EFFECT, TARGET, DISCARD,
    /** Free regions with cells: a cell touches another free region (enter, STOP, chunk load); the other cells stand still meanwhile. */
    FREE;

    static final Why[] ALL = values();

    boolean foreign() {
        return ordinal() >= CHUNK.ordinal();
    }
}
