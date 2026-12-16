package rustcore.free;

import java.util.Locale;

/**
 * Independent region clocks, enabled by default. -Druby.regions=off disables the hooks. This class must not name game classes: the mixin plugin loads it early.
 *
 * <p>Part 1e: mode {@code free} (the default): region ticks run on a pool of region threads (rustcore.free.Scheduler,
 * -Druby.free.threads, default 14), each region on its own clock, earliest ideal start first. The Server thread runs only the window
 * (all regions parked at the end of a tick: land changes, packets and commands, the original tickServer without the region work, entity
 * management) and the chunk part. Region threads load missing chunks through the Server thread while lending their region to its chunk
 * steps, enter other regions before they change them, and stop all regions for commands and changes of dimension.
 *
 * <p>Part 1d: mode {@code window} (-Druby.free.mode=window): the Server thread runs its own loop (rustcore.free.Global): STOP, a window with the
 * original tickServer stripped of the region work, release, the region ticks (still in turn on the Server thread, through the gate),
 * then the chunk part. Chunk work that touches land runs as steps that enter the owner region.
 *
 * <p>Part 1c: mode {@code turn} (-Druby.free.mode=turn). Every level is cut into regions by its land; each region has its
 * own scheduled ticks, entity list, block events, block entity tickers, random, neighbour updater and clocks, reached through forwarding
 * objects in the original fields. All regions still tick one after another on the Server thread, inside the original level tick.
 */
public final class Free {
    public static final boolean ON = "free".equals(System.getProperty(rustcore.RubyProperties.key("ruby.regions"), "free").trim().toLowerCase(Locale.ROOT));
    public static final String MODE = System.getProperty(rustcore.RubyProperties.key("ruby.free.mode"), "free").trim().toLowerCase(Locale.ROOT);
    /** Audit every this many ticks (0 = never). */
    public static final int AUDIT = Integer.getInteger(rustcore.RubyProperties.key("ruby.free.audit"), 100);
    /** A statistics line every this many ticks. */
    public static final int REPORT = Integer.getInteger(rustcore.RubyProperties.key("ruby.free.report"), 200);

    private Free() {}
}
