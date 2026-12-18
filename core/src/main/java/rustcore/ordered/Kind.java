package rustcore.ordered;

/** Selects the kind of ordered work performed. */
public enum Kind {
    /** Crowd and BoxTable on free region threads. */
    CROWD("crowd", true),
    /** Opt-in native path search relies on shadow validation and sampling, not provably bit-exact results. */
    PATH("path", false),
    /** entity collisions proven empty. */
    COLLIDERS("colliders", true),
    /** Per-entity block slab filled ahead by helpers. */
    SLAB("slab", true),
    /** Speculative path search, opt-in until its hit rate is measured. */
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
