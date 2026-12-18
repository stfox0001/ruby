package rustcore.free;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/** Spreads periodic timed autosaves across subsequent ticks; /save-all, mod saves, and shutdown saves remain whole.
 * Controlled by -Druby.free.autosaveSpread (default on). */
public final class AutosaveSpread {
    private static final boolean ON = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.autosaveSpread")));
    private static boolean now;

    public interface Data {
        void rustcore$saveOne();
    }

    public static void begin() {
        now = ON && Global.current() != null && !Lockstep.on();
    }

    /** Server thread window with all regions parked so saved data is never written concurrently with region ticks. */
    static void data(MinecraftServer server) {
        for (ServerLevel level : server.getAllLevels()) if (!level.noSave) ((Data) level.getDataStorage()).rustcore$saveOne();
    }

    /** Resets autosave flags (including on tick failure) so crash or shutdown saves never run spread. */
    public static void end() {
        now = levelData = false;
    }

    public static boolean now() {
        return now;
    }

    private static boolean levelData;

    public static void levelData(boolean inside) {
        levelData = inside;
    }

    public static boolean dataNow() {
        return now && levelData;
    }

    private AutosaveSpread() {}
}
