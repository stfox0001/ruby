package rustcore.free;

/**
 * Item 10: how long the Server thread waits for the regions to park before the window. The original gives one tick 60 s (the vanilla
 * ServerWatchdog's max-tick-time) and part 1e used to throw after 60 s of waiting, however busy the regions were. A region with 25k item
 * entities can need longer for one tick and still be working the whole time. So the wait is measured from the last progress, not from its
 * start: the caller passes a progress signature (a number that grows with every entity, block entity, chunk or block event a region
 * thread runs, every gate grant and every chunk step served), and the wait is a stall only when that number has not changed for
 * {@code limitNs}. A wait that goes on with progress gets a note every {@code noteNs}; {@code maxNs} (0 = none) still ends any wait.
 *
 * <p>Pure bookkeeping on the caller's clock: no thread, no lock. One instance per wait loop; {@link #begin} starts each wait.
 */
public final class Patience {
    public enum Verdict {
        /** Keep waiting. */
        WAIT,
        /** Keep waiting, and log how the wait stands (once per note period). */
        NOTE,
        /** No progress for the limit, or the wait passed the cap: end it as a hang (with the stacks). */
        STALLED
    }

    private final long limitNs, noteNs, maxNs;
    private long start, lastChange, lastNote, sig, changes;
    private boolean capped;

    public Patience(long limitNs, long noteNs, long maxNs) {
        if (limitNs <= 0) throw new IllegalArgumentException("limit " + limitNs);
        this.limitNs = limitNs;
        this.noteNs = noteNs;
        this.maxNs = maxNs;
    }

    /** A new wait starts at {@code now} with the progress signature {@code sig}. */
    public void begin(long sig, long now) {
        this.sig = sig;
        start = lastChange = lastNote = now;
        changes = 0;
        capped = false;
    }

    /** The verdict at {@code now}, with the progress signature as it stands. */
    public Verdict check(long sig, long now) {
        if (sig != this.sig) {
            this.sig = sig;
            lastChange = now;
            changes++;
        }
        if (now - lastChange > limitNs) return Verdict.STALLED;
        if (maxNs > 0 && now - start > maxNs) {
            capped = true;
            return Verdict.STALLED;
        }
        if (noteNs > 0 && now - start >= noteNs && now - lastNote >= noteNs) {
            lastNote = now;
            return Verdict.NOTE;
        }
        return Verdict.WAIT;
    }

    /** How long this wait has run. */
    public long waited(long now) {
        return now - start;
    }

    /** How long ago the signature last changed (the start if it never did). */
    public long idle(long now) {
        return now - lastChange;
    }

    /** How many times the signature changed in this wait. */
    public long changes() {
        return changes;
    }

    /** True if the last STALLED came from the cap, not from a lack of progress. */
    public boolean capped() {
        return capped;
    }

    public long limitNs() {
        return limitNs;
    }

    public long maxNs() {
        return maxNs;
    }
}
