package rustcore.ordered;

import java.util.concurrent.atomic.AtomicInteger;

/** Publishes ordered jobs by CAS only after the owner has written every input.
 * A helper may claim a reused job only after it has been published again, never while it is being gathered. */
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

    /** Only the owner resets a claim. Cancel a NEW job first and wait for any RUNNING job before rewriting inputs. */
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
