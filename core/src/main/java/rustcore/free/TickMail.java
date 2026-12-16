package rustcore.free;

import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * The tick mailbox of one region (fix, 2026-12-14). A thread that may not touch the region right now (the Server thread in a chunk
 * step that does not hold it while regions run, a ModernFix surrogate FULL step run from pollTask, a worker thread) does not write the
 * region's scheduled-tick maps; it posts the write here. Whoever holds the region (its thread at the start of the blockTicks and
 * fluidTicks units, any holder before its own tick write or read, the Server thread in the window, at a land change and at stop)
 * applies the posted writes in the order they were posted ({@link #drain}).
 *
 * <p>Lock-free: posts from any number of threads, one drainer at a time (the holder). The owner's path costs one volatile read
 * ({@link #isEmpty}) when nothing was posted.
 *
 * <p>Retirement: when the region retires (merged into another, or its land is gone), the Server thread {@link #close}s the mailbox and
 * then drains it once more. A post that sees the mailbox closed takes its write back if no drain took it yet; {@link #post} then says
 * false and the caller posts it to the region that owns the place now. A post that saw the mailbox open was offered before the close, so
 * the closing drain sees it: no write is lost and none is applied twice.
 */
public final class TickMail<O> implements Iterable<O> {
    private final ConcurrentLinkedQueue<O> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger size = new AtomicInteger();
    private volatile boolean closed;

    /**
     * Any thread. True: the write is in the mailbox (or was already taken by the closing drain). False: the mailbox was closed and the
     * write was taken back; the caller must post it elsewhere.
     */
    public boolean post(O op) {
        queue.offer(op);
        size.incrementAndGet();
        if (!closed) return true;
        if (queue.remove(op)) {
            size.decrementAndGet();
            return false;
        }
        return true;
    }

    /** The owner's fast test: one volatile read of the queue head. */
    public boolean isEmpty() {
        return queue.isEmpty();
    }

    /** Writes waiting, for the report (may be off by the posts running right now). */
    public int size() {
        return Math.max(0, size.get());
    }

    /** Holder only: the oldest waiting write, or null. */
    public O poll() {
        O op = queue.poll();
        if (op != null) size.decrementAndGet();
        return op;
    }

    /** Holder only: applies every waiting write in post order, also those posted while it drains. Returns how many. */
    public int drain(Consumer<? super O> apply) {
        int n = 0;
        O op;
        while ((op = poll()) != null) {
            apply.accept(op);
            n++;
        }
        return n;
    }

    /** Server thread, before the last drain of a retiring region: later posts go to the new owner. */
    public void close() {
        closed = true;
    }

    public boolean closed() {
        return closed;
    }

    /** Weakly consistent walk in post order, for reads of threads that may not drain (they must not miss a write just posted). */
    @Override
    public Iterator<O> iterator() {
        return queue.iterator();
    }
}
