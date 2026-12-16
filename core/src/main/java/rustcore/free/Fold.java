package rustcore.free;

/**
 * FOLD (plan section 9): all parts go back into one object on the shared clock, as without regions. Used for stop, /reload,
 * "region off", and when one region was alone for 10 s; unfolds again after 5 s with two regions. The land does the moving; this
 * class only decides when.
 */
public final class Fold {
    public static final long ALONE_NS = 10_000_000_000L, TOGETHER_NS = 5_000_000_000L;

    private final Land land;
    private long aloneSince = -1, manySince = -1;

    public Fold(Land land) {
        this.land = land;
    }

    /** Server thread, once per global tick. */
    public void check(long now) {
        int n = land.regions().size();
        if (!land.folded()) {
            manySince = -1;
            if (n <= 1) {
                if (aloneSince < 0) aloneSince = now;
                if (now - aloneSince >= ALONE_NS) land.fold();
            } else {
                aloneSince = -1;
            }
        } else {
            aloneSince = -1;
            if (land.partsOf(land.foldedSections()).size() >= 2) {
                if (manySince < 0) manySince = now;
                if (now - manySince >= TOGETHER_NS) land.unfold();
            } else {
                manySince = -1;
            }
        }
    }
}
