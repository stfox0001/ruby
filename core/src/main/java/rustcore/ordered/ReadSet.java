package rustcore.ordered;

/** Records up to {@link #MAX} (native copy address, version) reads and a PathTable generation for lock-free validation.
 * Writers store state, bump the monotonic version, then raise BlockEpoch; {@link #valid} reads BlockEpoch before
 * comparing versions so any concurrent write is detected. Single-threaded after publication. */
public final class ReadSet {
    public static final int MAX = 16;
    private static final long NEVER = -1, BROKEN = -2;

    public interface Versions {
        long version(long copyAddress);
    }

    final long[] copies = new long[MAX];
    final long[] versions = new long[MAX];
    int size;
    long generation;
    long checkedAt = NEVER;
    long compared, changed;

    public void clear() {
        size = 0;
        generation = 0;
        checkedAt = NEVER;
    }

    /** Records a copy read; returns false and marks broken if full. */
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

    /** Marks this read set permanently invalid until {@link #clear}. */
    public void broken() {
        checkedAt = BROKEN;
    }

    /** Returns true if no recorded copy or table generation has changed; fast-paths on unchanged BlockEpoch. */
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
