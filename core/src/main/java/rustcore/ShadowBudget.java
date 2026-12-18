package rustcore;

/** Caps shadow-mode comparison overhead to a configured wall-time share (default 1%).
 * Lock-free: concurrent edge calls may slightly exceed the share without affecting correctness. */
public final class ShadowBudget {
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

    /** Returns true if a shadow comparison is within budget now. */
    public boolean allow() {
        if (wait == 0 || System.nanoTime() >= nextAllowed) {
            compared++;
            return true;
        }
        skipped++;
        return false;
    }

    /** Records a completed comparison starting at startNanos and sets the next allowed time. */
    public void spent(long startNanos) {
        if (wait == 0) return;
        long now = System.nanoTime();
        nextAllowed = now + (long) ((now - startNanos) * wait);
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.ROOT, "%s compared %d, not compared %d (share %.3f)", name, compared, skipped, SHARE);
    }
}
