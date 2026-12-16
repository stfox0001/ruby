package rustcore.ordered;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The state of one job. The CAS is the only synchronisation. Frozen interface. Owner: part C.
 *
 * <pre>
 *   GATHERING --publish()--> NEW --claim()--> RUNNING --done()--> DONE
 *                             \--cancel()--> CANCELLED
 *   DONE / CANCELLED --reset()--> GATHERING     (owner only, before it writes the job again)
 * </pre>
 *
 * A new claim starts in GATHERING, so nobody can take a job whose inputs are still being written: the owner gathers, then publishes.
 * A helper that still holds a reference to an old job of the same object can only ever claim it after it was published again, when
 * it is complete. claim() therefore never sees half-written inputs.
 */
public final class Claim {
    public static final int NEW = 0, RUNNING = 1, DONE = 2, CANCELLED = 3, GATHERING = 4;
    private final AtomicInteger state = new AtomicInteger(GATHERING);

    /** NEW to RUNNING; false when someone else was first, it was cancelled, or it is not published. */
    public boolean claim() {
        return state.get() == NEW && state.compareAndSet(NEW, RUNNING);
    }

    /** RUNNING to DONE, by whoever claimed it. */
    public void done() {
        state.set(DONE);
    }

    /** NEW to CANCELLED; false when it already runs or ran (or was never published). */
    public boolean cancel() {
        return state.get() == NEW && state.compareAndSet(NEW, CANCELLED);
    }

    public int state() {
        return state.get();
    }

    /** GATHERING to NEW: the inputs are complete, anyone may claim it now. */
    public void publish() {
        if (!state.compareAndSet(GATHERING, NEW)) throw new IllegalStateException("publish in state " + state.get());
    }

    /**
     * Back to GATHERING, by the owner before it writes the job again. Allowed from DONE, CANCELLED and GATHERING; a NEW job must be
     * cancelled first, a RUNNING one must be waited for. Throws otherwise, because that would be a race with a helper.
     */
    public void reset() {
        int s = state.get();
        if (s == NEW || s == RUNNING || !state.compareAndSet(s, GATHERING)) throw new IllegalStateException("reset in state " + s);
    }

    /** DONE or CANCELLED (or never published): nobody runs it and nobody will. */
    public boolean idle() {
        int s = state.get();
        return s == DONE || s == CANCELLED || s == GATHERING;
    }
}
