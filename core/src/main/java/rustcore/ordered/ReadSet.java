package rustcore.ordered;

/**
 * What a precomputed answer read: up to {@link #MAX} (native copy address, version) pairs and the PathTable generation
 *. No locks, no allocation after construction.
 * Frozen interface. Owner: part A. Used by one thread at a time (the owner that checks it); filled before it is handed over
 * (the Claim's DONE store publishes it).
 *
 * <p>Why a check is exact: every writer of a copy stores the state, then a new version (unique for ever, see PathColumn), then
 * raises {@link BlockEpoch}. {@link #valid} reads the epoch first, then the versions. A change whose epoch raise came before that
 * first read has its version stored before it too, so the compare sees it. A change whose raise comes later moves the epoch away
 * from the value remembered here, so the next check compares again. Versions never repeat, so once a check failed the answer stays
 * unusable ({@code broken}) until {@link #clear}.
 */
public final class ReadSet {
    public static final int MAX = 16;
    private static final long NEVER = -1, BROKEN = -2;

    /** Reads the current version of a native copy (PathColumn on the game side, a fake in tests). */
    public interface Versions {
        long version(long copyAddress);
    }

    final long[] copies = new long[MAX];
    final long[] versions = new long[MAX];
    int size;
    long generation;
    /** The BlockEpoch value of the last successful check, NEVER, or BROKEN. */
    long checkedAt = NEVER;
    /** Checks that had to compare the versions, and those that found a change (for the pay model and tests). */
    long compared, changed;

    public void clear() {
        size = 0;
        generation = 0;
        checkedAt = NEVER;
    }

    /** False when full: the answer then must not be used. Adding makes the set unchecked again. */
    public boolean add(long copyAddress, long version) {
        if (size == MAX) {
            checkedAt = BROKEN;
            return false;
        }
        copies[size] = copyAddress;
        versions[size++] = version;
        if (checkedAt != BROKEN) checkedAt = NEVER;
        return true;
    }

    public void generation(long g) {
        generation = g;
        if (checkedAt != BROKEN) checkedAt = NEVER;
    }

    public int size() {
        return size;
    }

    public long copy(int i) {
        return copies[i];
    }

    public long version(int i) {
        return versions[i];
    }

    public long generation() {
        return generation;
    }

    /** Marks the answer unusable until clear(), for example when its fill failed. */
    public void broken() {
        checkedAt = BROKEN;
    }

    /** True when nothing that was read has changed. One volatile load when no copy changed anywhere since the last check. */
    public boolean valid(Versions now, long tableGeneration) {
        long epoch = BlockEpoch.now();
        long at = checkedAt;
        if (at == epoch) return true;
        if (at == BROKEN || size == 0) return false;
        compared++;
        if (generation != tableGeneration) return fail();
        for (int i = 0; i < size; i++) if (now.version(copies[i]) != versions[i]) return fail();
        checkedAt = epoch;
        return true;
    }

    private boolean fail() {
        changed++;
        checkedAt = BROKEN;
        return false;
    }

    public long compared() {
        return compared;
    }

    public long changed() {
        return changed;
    }
}
