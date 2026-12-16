package rustcore.free;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * Per-region stall detection (WATCHDOG): one {@link Slot} per pool thread. The thread marks when its region tick begins and ends; a
 * single low-priority monitor thread asks {@link #check} now and then. A tick that has been running longer than the limit is reported
 * once ({@link Verdict#STALLED}); when that tick ends, its end is reported once ({@link Verdict#ENDED}). The thread's two writes per tick
 * are opaque stores (plain moves on x86): no fence, no lock, never waits for the monitor. The monitor never touches the region.
 *
 * <p>A stall of the whole server (the Server thread, the window) is not this class's business: the original ServerWatchdog handles it.
 */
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

    /** One pool thread. Written by that thread (begin, end), read by the monitor. */
    public static final class Slot {
        /** System.nanoTime when the running tick began; 0 between ticks. Opaque. */
        private long began;
        /** What the tick runs (the region's data); for the report only. Opaque. */
        private Object what;
        // The monitor's own state, touched only by the monitor thread.
        private long reported;
        private Object reportedWhat;
        private long endedAfter;

        /** The pool thread, before a region tick. */
        public void begin(Object what, long now) {
            WHAT.setOpaque(this, what);
            BEGAN.setOpaque(this, now == 0 ? 1 : now);
        }

        /** The pool thread, after the tick (also after a throw). */
        public void end() {
            BEGAN.setOpaque(this, 0L);
        }

        /** The monitor: when the running tick began, 0 if none. */
        public long began() {
            return (long) BEGAN.getOpaque(this);
        }

        public Object what() {
            return WHAT.getOpaque(this);
        }

        /** The monitor: what the stall it reported last was about (null if none is open). */
        public Object reportedWhat() {
            return reportedWhat;
        }

        /** The monitor, after ENDED: how long that tick ran, at most one look late. */
        public long endedAfter() {
            return endedAfter;
        }

        /** The monitor: when the stall it reported last began (0 if none is open). */
        public long reportedBegan() {
            return reported;
        }
    }

    /** Stall limit in nanoseconds; 0 or less: never stalled. */
    public final long limit;

    public Stall(long limitNanos) {
        this.limit = limitNanos;
    }

    /**
     * The monitor thread, for one slot. STALLED once for each tick that runs longer than the limit; ENDED once when such a tick is over
     * (the slot is idle or runs another tick); NONE otherwise.
     */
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

    /** The interval at which the monitor should look: a quarter of the limit, between 100 ms and 1 s. */
    public long period() {
        return Math.max(100_000_000L, Math.min(1_000_000_000L, limit / 4));
    }
}
