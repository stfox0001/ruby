package rustcore.free;

/** Server-thread STOP policy: interrupts only for a cheap window and an isolated straggler. */
public final class StopRule {
    private long windowMean, lastWindow;
    private boolean stoppedLast;

    /** Records every window (including full parks) so the rule can recover without speculative STOPs. */
    public void record(long duration, boolean stopped) {
        lastWindow = duration;
        windowMean = mean(windowMean, duration);
        stoppedLast = stopped;
    }

    /** Requires a full park since the last STOP and predicted window cost <= period / 10. */
    public boolean cheap(long period) {
        return !stoppedLast && lastWindow > 0 && Math.max(lastWindow, windowMean) <= period / 10;
    }

    /** Counts all heavy peers (including parked ones) since they couple at the next barrier. */
    public static <T> boolean multipleHeavy(Iterable<T> live, java.util.function.ToLongFunction<T> mean, long period) {
        boolean found = false;
        for (T region : live) {
            if (mean.applyAsLong(region) <= period) continue;
            if (found) return true;
            found = true;
        }
        return false;
    }

    /** Interrupts only after one full period of progress and not when the tick is predicted to finish soon. */
    public boolean straggler(long mean, long began, long now, long period) {
        long age = now - began;
        return age >= period && helps(mean, began, now, period)
                && (age > SPIKE * period || mean - age >= 2 * Math.max(lastWindow, windowMean));
    }

    public static final int SPIKE = 2;

    public static final double NEW = 0.25;

    public static long mean(long old, long took) {
        if (took < 0) took = 0;
        if (old <= 0) return took;
        return (long) (old * (1 - NEW) + took * NEW);
    }

    /** True if a region's mean exceeds period or its current tick has run past SPIKE * period. */
    public static boolean helps(long mean, long began, long now, long period) {
        return mean > period || now - began > SPIKE * period;
    }

    /** True if any active region (began[i] != 0) satisfies helps(). */
    public static boolean anyHelps(long[] means, long[] began, int n, long now, long period) {
        for (int i = 0; i < n; i++) {
            if (began[i] != 0 && helps(means[i], began[i], now, period)) return true;
        }
        return false;
    }
}
