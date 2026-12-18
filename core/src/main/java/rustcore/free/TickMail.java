package rustcore.free;

import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Lock-free mailbox serializing non-owner writes; the holder drains in enqueue order before touching tick maps.
 * On retirement call close() before final drain so writers redirect only entries not yet taken. */
public final class TickMail<O> implements Iterable<O> {
    private final ConcurrentLinkedQueue<O> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger size = new AtomicInteger();
    private volatile boolean closed;

    /** Any thread: enqueues op, returning false only if closed and successfully retracted for redirect. */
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

    public boolean isEmpty() {
        return queue.isEmpty();
    }

    public int size() {
        return Math.max(0, size.get());
    }

    public O poll() {
        O op = queue.poll();
        if (op != null) size.decrementAndGet();
        return op;
    }

    /** Holder only: drains and applies all queued writes in enqueue order. */
    public int drain(Consumer<? super O> apply) {
        int n = 0;
        O op;
        while ((op = poll()) != null) {
            apply.accept(op);
            n++;
        }
        return n;
    }

    /** Server thread: closes mailbox before final drain so new posts redirect to the new owner. */
    public void close() {
        closed = true;
    }

    public boolean closed() {
        return closed;
    }

    @Override
    public Iterator<O> iterator() {
        return queue.iterator();
    }
}
