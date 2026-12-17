package rustcore.ordered;

import java.util.Locale;

/** Shared JNI bridge reads only this field. The active copy has its own feature switches. */
public final class OrderedFlag {
    public static final boolean ON = enabled();

    private OrderedFlag() {}

    private static boolean enabled() {
        String value = System.getProperty("ruby.ordered", System.getProperty("rustcore.ordered", "on"))
                .trim().toLowerCase(Locale.ROOT);
        return value.equals("on") || value.equals("audit");
    }
}
