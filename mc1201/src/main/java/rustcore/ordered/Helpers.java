package rustcore.ordered;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Who runs batches (plan section 8). Helpers run only {@link LookBatch#run}, which touches no game object and calls no game code.
 * <ul>
 * <li>Free regions: no new threads. A free region thread that has no due region tick (and no cells job) takes one batch
 * ({@link #runOne}, from free.Scheduler.take), so a region tick waits at most one batch. The scheduler hands in a waker
 * ({@link #useRegionThreads}) that wakes one idle region thread when a batch is published.
 * <li>Regions off: a small pool of min(cores - 2, 8) daemon threads at below-normal priority (the owner never waits for them), started at the first published batch
 * and parked while there is nothing to do. With fewer than three cores there is no pool: the owner fills inline or the original
 * runs.
 * </ul>
 * With -Druby.ordered off nothing here ever runs and no thread is started.
 */
public final class Helpers {
    /** Windows whose loop runs now; helpers look for NEW batches only there. Copied on change (twice per loop). */
    private static volatile Window[] active = new Window[0];
    private static final Object ACTIVE_LOCK = new Object();
    /** Published and not yet claimed or cancelled. */
    private static final AtomicInteger PENDING = new AtomicInteger();
    private static volatile Runnable regionWaker;
    static final int POOL = Math.min(Runtime.getRuntime().availableProcessors() - 2, 8);
    private static final ConcurrentLinkedQueue<Thread> IDLE = new ConcurrentLinkedQueue<>();
    private static boolean poolStarted;
    // Counts for the report.
    static final AtomicInteger RAN = new AtomicInteger();

    private Helpers() {}

    /** A free region thread with nothing due asks for one batch; false when there is none. Never blocks. */
    public static boolean runOne() {
        if (PENDING.get() <= 0) return false;
        Window[] ws = active;
        for (Window w : ws) {
            for (LookBatch b : w.batches) {
                if (b.claim().claim()) {
                    claimed();
                    run(b);
                    RAN.incrementAndGet();
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether a published batch waits for a helper (a hint: read without a lock). */
    public static boolean pending() {
        return PENDING.get() > 0;
    }

    /** The free scheduler's waker for one idle region thread, or null when the free scheduler stops. */
    public static void useRegionThreads(Runnable waker) {
        regionWaker = waker;
    }

    static void run(LookBatch b) {
        try {
            if (!Window.broken) b.run();
        } catch (Throwable t) {
            Window.broken(t);
        } finally {
            // The batch reads no copy any more: its chunks and its pin go before done(), after which the owner may reuse the batch.
            b.dropKeep();
            int pin = b.pin;
            b.pin = -1;
            BlockEpoch.unpin(pin);
            b.claim().done();
        }
    }

    static void register(Window w) {
        synchronized (ACTIVE_LOCK) {
            Window[] ws = active;
            for (Window x : ws) if (x == w) return;
            Window[] n = java.util.Arrays.copyOf(ws, ws.length + 1);
            n[ws.length] = w;
            active = n;
        }
    }

    static void unregister(Window w) {
        synchronized (ACTIVE_LOCK) {
            Window[] ws = active;
            int at = -1;
            for (int i = 0; i < ws.length; i++) if (ws[i] == w) at = i;
            if (at < 0) return;
            Window[] n = new Window[ws.length - 1];
            System.arraycopy(ws, 0, n, 0, at);
            System.arraycopy(ws, at + 1, n, at, ws.length - at - 1);
            active = n;
        }
    }

    static void published() {
        PENDING.incrementAndGet();
        Runnable waker = regionWaker;
        if (waker != null) {
            waker.run();
            return;
        }
        if (POOL <= 0) return;
        if (!poolStarted) startPool();
        Thread t = IDLE.poll();
        if (t != null) LockSupport.unpark(t);
    }

    static void claimed() {
        PENDING.decrementAndGet();
    }

    static void cancelled() {
        PENDING.decrementAndGet();
    }

    private static synchronized void startPool() {
        if (poolStarted) return;
        poolStarted = true;
        for (int i = 1; i <= POOL; i++) {
            Thread t = new Thread(Helpers::helper, "ruby ordered helper " + i);
            t.setDaemon(true);
            // Java 3 and 4 are THREAD_PRIORITY_BELOW_NORMAL on Windows (nice +x where the OS allows it on Linux).
            t.setPriority(Thread.NORM_PRIORITY - 2);
            t.start();
        }
    }

    private static void helper() {
        Thread me = Thread.currentThread();
        while (true) {
            if (runOne()) continue;
            IDLE.add(me);
            // Published after this thread looked: take it back from the idle list and look again, so no wake-up is lost.
            if (PENDING.get() > 0 && IDLE.remove(me)) continue;
            LockSupport.park(Helpers.class);
            IDLE.remove(me);
        }
    }
}
