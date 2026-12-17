package rustcore.free;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/**
 * The autosave every 6000 ticks walks every loaded chunk and every saved data file in one tick; with an explorer's 10000 chunks that was
 * a stop of 1.4 s for everybody. Here it only notes what to save, and the next ticks save it, about 2 ms each. /save-all, a mod's save
 * and the save of a stopping server are whole, as before, and end a spread one. -Druby.free.autosaveSpread=false turns it off.
 */
public final class AutosaveSpread {
    private static final boolean ON = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.autosaveSpread")));
    /** Server thread: inside the timed autosave. */
    private static boolean now;

    /** On DimensionDataStorage. */
    public interface Data {
        void rustcore$saveOne();
    }

    public static void begin() {
        now = ON && Global.current() != null && !Lockstep.on();
    }

    /** Global's window, every region parked: a mod's saved data may be changed by any region, so it is never written beside them. */
    static void data(MinecraftServer server) {
        for (ServerLevel level : server.getAllLevels()) if (!level.noSave) ((Data) level.getDataStorage()).rustcore$saveOne();
    }

    /** Also when the tick fails: the save of a crashing server must never find a mark of the autosave. */
    public static void end() {
        now = levelData = false;
    }

    public static boolean now() {
        return now;
    }

    /** Inside the level's own data save of the timed autosave: a mod's DimensionDataStorage.save in a save event stays whole. */
    private static boolean levelData;

    public static void levelData(boolean inside) {
        levelData = inside;
    }

    public static boolean dataNow() {
        return now && levelData;
    }

    private AutosaveSpread() {}
}
