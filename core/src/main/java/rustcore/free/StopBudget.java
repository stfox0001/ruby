package rustcore.free;

/**
 * Space requests by at least the last measured cost divided by the share. Keep the moving
 * average as a floor for jitter. The last STOP can still overshoot before its cost is known.
 * Server thread only. Times are System.nanoTime values.
 */
public final class StopBudget {
    /** Weight of the newest STOP in the running cost. */
    static final double NEW = 0.2;

    private final double share;
    private double cost;
    private double lastCost;
    private boolean any;
    private long lastAsk;
    /** Global ticks whose window would have used the STOP but waited for a full park because of the budget, since the last report. */
    public long throttled;

    /** share: the part of a region's time STOPs may take, 0 to 1 (1 or more: no limit; 0 or less: never a STOP). */
    public StopBudget(double share) {
        this.share = share;
    }

    /** May a STOP be asked at {@code now}? */
    public boolean allows(long now) {
        if (share <= 0) return false;
        if (!any || share >= 1) return true;
        return now - lastAsk >= gap();
    }

    /** The least time between two STOPs now, ns. */
    public long gap() {
        if (!any || share >= 1) return 0;
        if (share <= 0) return Long.MAX_VALUE;
        return (long) Math.ceil(Math.max(lastCost, cost) / share);
    }

    /** The running cost of one STOP to a region stopped mid-tick, ns. */
    public long cost() {
        return (long) cost;
    }

    /**
     * A window under the STOP was asked at {@code ask} and released at {@code end}; {@code midTick} regions were stopped in the middle of
     * their tick. A STOP that found every region at its tick end cost nobody anything and is not counted.
     */
    public void stopped(long ask, long end, int midTick) {
        if (midTick <= 0) return;
        double c = Math.max(0L, end - ask);
        lastCost = c;
        cost = any ? cost * (1 - NEW) + c * NEW : c;
        any = true;
        lastAsk = ask;
    }
}
