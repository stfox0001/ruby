package rustcore.free;

/** Tracks whether a Server-thread park wait is making progress (via a caller-supplied signature)
 * instead of timing out on total duration alone; single-threaded bookkeeping on the caller's clock. */
public final class Patience {
    public enum Verdict {
        WAIT,
        NOTE,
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

    /** Starts a new wait at {@code now} with initial progress signature {@code sig}. */
    public void begin(long sig, long now) {
        this.sig = sig;
        start = lastChange = lastNote = now;
        changes = 0;
        capped = false;
    }

    /** Evaluates the wait at {@code now}: STALLED after limitNs idle or maxNs total, NOTE every noteNs. */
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

    public long waited(long now) {
        return now - start;
    }

    public long idle(long now) {
        return now - lastChange;
    }

    public long changes() {
        return changes;
    }

    /** True if the last STALLED verdict was caused by maxNs rather than idle time. */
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
