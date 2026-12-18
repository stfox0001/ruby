package rustcore.free;

import java.util.concurrent.locks.LockSupport;

/** Load-adjusted test clock whose steps are capped at CAP_NS so host CPU starvation slows timeouts
 * while genuine deadlocks still advance at wall-clock speed; WALL_CAP_NS bounds total wall time. */
final class LoadClock {
    static final long CAP_NS = 20_000_000L;
    static final long WALL_CAP_NS = 600_000_000_000L;
    private static volatile long now;

    static {
        Thread t = new Thread(() -> {
            long last = System.nanoTime();
            while (true) {
                LockSupport.parkNanos(1_000_000L);
                long n = System.nanoTime();
                now += Math.min(n - last, CAP_NS);
                last = n;
            }
        }, "load-clock");
        t.setDaemon(true);
        // Lowest priority so under CPU load this thread starves at least as much as the test threads.
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private LoadClock() {}

    /** Returns load-adjusted nanoseconds elapsed since class load. */
    static long now() {
        return now;
    }

    /** Returns wall-to-load time ratio since the given start readings (1.0 when CPU is free). */
    static double ratio(long wallStart, long loadStart) {
        long l = now() - loadStart;
        return l <= 0 ? 0 : (double) (System.nanoTime() - wallStart) / l;
    }

    static final double BUSY = 1.5;
    static final double BUSY_WAIT = 1.15;

    static String slowdown(long wallStart, long loadStart) {
        long l = now() - loadStart, w = System.nanoTime() - wallStart;
        return l <= 0 ? "n/a" : String.format("%.1fx", (double) w / l);
    }
}
