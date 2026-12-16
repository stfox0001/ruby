package rustcore.ordered;

/**
 * The kinds of ordered work. Frozen interface: change it only on branch ordered-parallel,
 * agreed by parts A, B and C. Owner: part C.
 */
public enum Kind {
    /** Stage 0: Crowd and BoxTable on free region threads (part C). */
    CROWD("crowd", true),
    /**
     * Stage 0: Rust path search on free region threads (part B). Opt-in: its answers are not exact by construction but trust-based,
     * like mode=rust on the server thread (equal shadow comparisons first, then 1 in 256 or 32 checked), so it is not part of the
     * bit-exact default.
     */
    PATH("path", false),
    /** C2: entity collisions proven empty (part A). */
    COLLIDERS("colliders", true),
    /** Per-entity block slab filled ahead by helpers (parts A, B, C). */
    SLAB("slab", true),
    /** Speculative path search, opt-in until its hit rate is measured (part B). */
    PATHSPEC("pathspec", false);

    /** The name in -Druby.ordered.kinds. */
    public final String id;
    /** Whether the kind is on when -Druby.ordered.kinds is not given. */
    public final boolean byDefault;

    Kind(String id, boolean byDefault) {
        this.id = id;
        this.byDefault = byDefault;
    }
}
