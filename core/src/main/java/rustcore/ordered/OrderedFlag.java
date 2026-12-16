package rustcore.ordered;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * -Druby.ordered=off|on|audit, read once at start. The default is on (all features on, user 2026-12-11); off: then no ordered mixin
 * applies, no thread starts and no memory is taken, and every new branch in old files starts with a test of {@link #ON}, a constant.
 * audit is on plus a comparison of every hit with the original, whose result is always the one used. Unknown values mean off.
 * Frozen interface. Owner: part C.
 */
public final class OrderedFlag {
    public static final String VALUE = System.getProperty(rustcore.RubyProperties.key("ruby.ordered"), "on").trim().toLowerCase(Locale.ROOT);
    public static final boolean AUDIT = VALUE.equals("audit");
    public static final boolean ON = AUDIT || VALUE.equals("on");
    private static final Set<Kind> KINDS = kinds(System.getProperty(rustcore.RubyProperties.key("ruby.ordered.kinds")));

    private OrderedFlag() {}

    /** Whether the switch and this kind are on. Fixed for the whole run; the pay model may still turn a kind off for a while. */
    public static boolean kind(Kind k) {
        return ON && KINDS.contains(k);
    }

    static Set<Kind> kinds(String list) {
        Set<Kind> set = EnumSet.noneOf(Kind.class);
        if (list == null) {
            for (Kind k : Kind.values()) if (k.byDefault) set.add(k);
            return set;
        }
        for (String part : list.split(",")) {
            String id = part.trim().toLowerCase(Locale.ROOT);
            for (Kind k : Kind.values()) if (k.id.equals(id)) set.add(k);
        }
        return set;
    }
}
