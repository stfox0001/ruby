package rustcore.cells;

import java.util.Locale;

/** The switches of the cells. Must not touch game classes: the mixin plugin reads them before any game class is changed. */
public final class Switch {
    /** -Druby.cells=on cuts the entity phase into cells. Needs -Druby.regions=on and the mode split or parallel. */
    public static final boolean ON = on("ruby.cells");
    /** Counts adds and removals of entities for the census command. Always on together with the cells. */
    public static final boolean CENSUS = ON || on("ruby.census");

    private Switch() {}

    private static boolean on(String name) {
        return "on".equals(System.getProperty(rustcore.RubyProperties.key(name), "off").trim().toLowerCase(Locale.ROOT));
    }
}
