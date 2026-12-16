package rustcore;

/**
 * Shadow mode runs the original code and, next to it, the faster version only to compare. The comparisons are extra work on the thread
 * that ticks, so each kind of comparison may use only a share of the wall time: after a comparison that took t, the next one of that
 * kind is allowed only after t * (1 / share - 1). In between, the original code runs alone, exactly as with a comparison (shadow mode
 * never uses the answer of the faster version). With -Druby.shadow.share=1 every call is compared, as before.
 *
 * <p>Read and written without a lock: two threads may both start a comparison at the edge, which only makes the share a bit larger.
 */
public final class ShadowBudget {
    /** Share of the wall time per kind of comparison; default 1 % (0.5 ms of a 50 ms tick). */
    public static final double SHARE = share();

    private final String name;
    private final double wait;
    private volatile long nextAllowed;
    private volatile long compared, skipped;

    public ShadowBudget(String name) {
        this.name = name;
        wait = SHARE >= 1 ? 0 : 1 / SHARE - 1;
    }

    private static double share() {
        String s = System.getProperty(rustcore.RubyProperties.key("ruby.shadow.share"));
        if (s == null) return 0.01;
        try {
            double v = Double.parseDouble(s.trim());
            return v > 0 && v <= 1 ? v : 0.01;
        } catch (NumberFormatException e) {
            return 0.01;
        }
    }

    /** True if this call may be compared now. */
    public boolean allow() {
        if (wait == 0 || System.nanoTime() >= nextAllowed) {
            compared++;
            return true;
        }
        skipped++;
        return false;
    }

    /** After a compared call that started at {@code startNanos} (System.nanoTime). */
    public void spent(long startNanos) {
        if (wait == 0) return;
        long now = System.nanoTime();
        nextAllowed = now + (long) ((now - startNanos) * wait);
    }

    /** For the report lines. */
    @Override
    public String toString() {
        return String.format(java.util.Locale.ROOT, "%s compared %d, not compared %d (share %.3f)", name, compared, skipped, SHARE);
    }
}
