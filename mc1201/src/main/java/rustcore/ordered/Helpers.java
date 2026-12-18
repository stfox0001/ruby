package rustcore.ordered;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/** Schedules off-owner LookBatch native fills without touching game objects.
 * Uses idle region threads when free regions are active, or a small below-normal daemon pool otherwise. */
public final class Helpers {
    private static volatile Window[] active = new Window[0];
    private static final Object ACTIVE_LOCK = new Object();
    private static final AtomicInteger PENDING = new AtomicInteger();
    private static volatile Runnable regionWaker;
    static final int POOL = Math.min(Runtime.getRuntime().availableProcessors() - 2, 8);
    private static final ConcurrentLinkedQueue<Thread> IDLE = new ConcurrentLinkedQueue<>();
    private static boolean poolStarted;
    static final AtomicInteger RAN = new AtomicInteger();

    private Helpers() {}

    /** Claims and runs at most one pending batch without blocking; returns false if none are available. */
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

    public static boolean pending() {
        return PENDING.get() > 0;
    }

    public static void useRegionThreads(Runnable waker) {
        regionWaker = waker;
    }

    static void run(LookBatch b) {
        try {
            if (!Window.broken) b.run();
        } catch (Throwable t) {
            Window.broken(t);
        } finally {
            // Release chunk refs and BlockEpoch pin before done(), since the owner may immediately reuse the batch.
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
            t.setPriority(Thread.NORM_PRIORITY - 2);
            t.start();
        }
    }

    private static void helper() {
        Thread me = Thread.currentThread();
        while (true) {
            if (runOne()) continue;
            IDLE.add(me);
            // Recheck after adding to IDLE to avoid missing a concurrent publish wake-up.
            if (PENDING.get() > 0 && IDLE.remove(me)) continue;
            LockSupport.park(Helpers.class);
            IDLE.remove(me);
        }
    }
}
