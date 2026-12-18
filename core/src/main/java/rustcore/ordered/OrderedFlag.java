package rustcore.ordered;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/** Reads the ordered-work switch once. Off and unknown values disable the hooks and helper startup.
 * Audit runs the work and compares every hit, but always returns the original result. */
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
