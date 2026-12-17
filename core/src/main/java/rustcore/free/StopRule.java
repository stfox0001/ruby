package rustcore.free;

/** Server-thread policy. A STOP is useful only for a cheap window and an isolated straggler. */
public final class StopRule {
    private long windowMean, lastWindow;
    private boolean stoppedLast;

    /** Include full parks so that the rule can recover without speculative STOPs. */
    public void record(long duration, boolean stopped) {
        lastWindow = duration;
        windowMean = mean(windowMean, duration);
        stoppedLast = stopped;
    }

    /** Leave a full park between interruptions. Use at most a tenth of a period as the predicted cost. */
    public boolean cheap(long period) {
        return !stoppedLast && lastWindow > 0 && Math.max(lastWindow, windowMean) <= period / 10;
    }

    /** Count even parked heavy peers: an early finisher is still coupled to the next barrier. */
    public static <T> boolean multipleHeavy(Iterable<T> live, java.util.function.ToLongFunction<T> mean, long period) {
        boolean found = false;
        for (T region : live) {
            if (mean.applyAsLong(region) <= period) continue;
            if (found) return true;
            found = true;
        }
        return false;
    }

    /** Wait one period of actual progress before interrupting, and avoid predicted near finishes. */
    public boolean straggler(long mean, long began, long now, long period) {
        long age = now - began;
        return age >= period && helps(mean, began, now, period)
                && (age > SPIKE * period || mean - age >= 2 * Math.max(lastWindow, windowMean));
    }

    /** A tick that has run this many periods is a spike: the STOP helps whatever the mean says. */
    public static final int SPIKE = 2;

    /** Weight of the newest tick in the running mean of a region's tick time. */
    public static final double NEW = 0.25;

    /** The running mean after one more tick of {@code took} ns (wall time without the window STOP's holds); the first tick sets it. */
    public static long mean(long old, long took) {
        if (took < 0) took = 0;
        if (old <= 0) return took;
        return (long) (old * (1 - NEW) + took * NEW);
    }

    /**
     * Does a STOP help for this one region, which is in its tick now? {@code mean}: its running mean tick time (0: none yet);
     * {@code began}: when its current tick began (System.nanoTime); {@code period}: the region tick period (50 ms).
     */
    public static boolean helps(long mean, long began, long now, long period) {
        return mean > period || now - began > SPIKE * period;
    }

    /**
     * Does a STOP help for any of these regions? {@code means[i]} and {@code began[i]} as in {@link #helps}; {@code began[i] == 0} means
     * region i is not in its tick (parked, idle or waiting to begin): it never keeps the window waiting long, so it does not count.
     */
    public static boolean anyHelps(long[] means, long[] began, int n, long now, long period) {
        for (int i = 0; i < n; i++) {
            if (began[i] != 0 && helps(means[i], began[i], now, period)) return true;
        }
        return false;
    }
}
