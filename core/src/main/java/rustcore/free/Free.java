package rustcore.free;

import java.util.Locale;

/** Selects independent region clocks. Do not reference game classes: the mixin plugin loads this early.
 * Free mode uses a region pool; window and turn modes tick regions serially on the server thread. */
public final class Free {
    public static final boolean ON = "free".equals(System.getProperty(rustcore.RubyProperties.key("ruby.regions"), "free").trim().toLowerCase(Locale.ROOT));
    public static final String MODE = System.getProperty(rustcore.RubyProperties.key("ruby.free.mode"), "free").trim().toLowerCase(Locale.ROOT);
    /** Audit every this many ticks (0 = never). */
    public static final int AUDIT = Integer.getInteger(rustcore.RubyProperties.key("ruby.free.audit"), 100);
    /** A statistics line every this many ticks. */
    public static final int REPORT = Integer.getInteger(rustcore.RubyProperties.key("ruby.free.report"), 200);

    private Free() {}
}
