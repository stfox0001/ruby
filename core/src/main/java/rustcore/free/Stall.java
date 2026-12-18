package rustcore.free;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/** Lock-free per-region stall detector: each pool thread writes opaque tick start/end timestamps
 * to its Slot, and a monitor thread polls check() to report STALLED and ENDED once per stall. */
public final class Stall {
    public enum Verdict { NONE, STALLED, ENDED }

    private static final VarHandle BEGAN, WHAT;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            BEGAN = l.findVarHandle(Slot.class, "began", long.class);
            WHAT = l.findVarHandle(Slot.class, "what", Object.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Per-worker slot: begin/end written by the pool thread (opaque); monitor fields by monitor only. */
    public static final class Slot {
        private long began;
        private Object what;
        private long reported;
        private Object reportedWhat;
        private long endedAfter;

        /** Pool thread: records tick start (0 is remapped to 1). */
        public void begin(Object what, long now) {
            WHAT.setOpaque(this, what);
            BEGAN.setOpaque(this, now == 0 ? 1 : now);
        }

        /** Pool thread: clears running tick marker after tick end or failure. */
        public void end() {
            BEGAN.setOpaque(this, 0L);
        }

        public long began() {
            return (long) BEGAN.getOpaque(this);
        }

        public Object what() {
            return WHAT.getOpaque(this);
        }

        public Object reportedWhat() {
            return reportedWhat;
        }

        public long endedAfter() {
            return endedAfter;
        }

        public long reportedBegan() {
            return reported;
        }
    }

    /** Stall threshold in nanoseconds; <= 0 disables detection. */
    public final long limit;

    public Stall(long limitNanos) {
        this.limit = limitNanos;
    }

    /** Monitor thread: returns STALLED once when a tick exceeds limit, ENDED once after it finishes,
     * and NONE otherwise. */
    public Verdict check(Slot s, long now) {
        long b = s.began();
        if (s.reported != 0 && b != s.reported) {
            s.endedAfter = now - s.reported;
            s.reported = 0;
            return Verdict.ENDED;
        }
        if (limit <= 0 || b == 0 || b == s.reported) return Verdict.NONE;
        if (now - b <= limit) return Verdict.NONE;
        s.reported = b;
        s.reportedWhat = s.what();
        return Verdict.STALLED;
    }

    /** Polling interval for the monitor (quarter of limit, clamped to 100 ms..1 s). */
    public long period() {
        return Math.max(100_000_000L, Math.min(1_000_000_000L, limit / 4));
    }
}
