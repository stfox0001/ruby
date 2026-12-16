package rustcore.free;

import java.util.concurrent.locks.LockSupport;

/**
 * Time for the model tests' progress limits that slows down when this process does not get the CPU. A daemon thread sleeps 1 ms at a
 * time and adds the time that really passed, but at most CAP_NS per step: when the machine is busy and the test's threads are not
 * scheduled for a while, the step is late and only CAP_NS counts. A real deadlock or hang leaves the CPU free, so there this time runs as
 * fast as the wall clock and a hang is still found after the same time. WALL_CAP_NS bounds any limit in wall time as well.
 */
final class LoadClock {
    static final long CAP_NS = 20_000_000L;
    /** No limit waits longer than this in wall time, however busy the machine is. */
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
        // Lowest priority: under load it then starves at least as much as the test's threads (a 1 ms sleeper alone gets the wake-up
        // boost and hardly notices); on a free machine, or in a hang that leaves the CPU free, it still runs like the wall clock.
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private LoadClock() {}

    /** Nanoseconds of load-adjusted time since the class was loaded. */
    static long now() {
        return now;
    }

    /** Wall seconds per load-adjusted second since a pair of readings (1.0 when the CPU is free, 0 before any load time passed). */
    static double ratio(long wallStart, long loadStart) {
        long l = now() - loadStart;
        return l <= 0 ? 0 : (double) (System.nanoTime() - wallStart) / l;
    }

    /** At or above this ratio the machine counts as busy: limits may wait longer, but never past WALL_CAP_NS. */
    static final double BUSY = 1.5;
    /**
     * For a wait without progress: at or above this ratio over the wait the machine counts as busy. Lower than BUSY: a hung test uses
     * almost no CPU, so on a free machine LoadClock then keeps pace (about 1.0x), while starved waits measured 1.3x to 3.6x.
     */
    static final double BUSY_WAIT = 1.15;

    /** How much the wall clock ran ahead since a pair of readings: wall seconds per load-adjusted second (1.0 when the CPU is free). */
    static String slowdown(long wallStart, long loadStart) {
        long l = now() - loadStart, w = System.nanoTime() - wallStart;
        return l <= 0 ? "n/a" : String.format("%.1fx", (double) w / l);
    }
}
