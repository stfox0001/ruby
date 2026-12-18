package rustcore.free;

/** Rate-limits safe-point STOPs by spacing requests by max(lastCost, movingAvg) / share.
 * Server thread only; timestamps are System.nanoTime values. */
public final class StopBudget {
    static final double NEW = 0.2;

    private final double share;
    private double cost;
    private double lastCost;
    private boolean any;
    private long lastAsk;
    public long throttled;

    public StopBudget(double share) {
        this.share = share;
    }

    public boolean allows(long now) {
        if (share <= 0) return false;
        if (!any || share >= 1) return true;
        return now - lastAsk >= gap();
    }

    public long gap() {
        if (!any || share >= 1) return 0;
        if (share <= 0) return Long.MAX_VALUE;
        return (long) Math.ceil(Math.max(lastCost, cost) / share);
    }

    public long cost() {
        return (long) cost;
    }

    /** Records a completed STOP window; ignored if no regions were stopped mid-tick. */
    public void stopped(long ask, long end, int midTick) {
        if (midTick <= 0) return;
        double c = Math.max(0L, end - ask);
        lastCost = c;
        cost = any ? cost * (1 - NEW) + c * NEW : c;
        any = true;
        lastAsk = ask;
    }
}
