package rustcore.free;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.DerivedLevelData;

/** Propagates external game-time jumps (setGameTime outside vanilla's +1 tick) to all
 * region clocks sharing that level data so game-time throttles match vanilla behavior. */
public final class GameJump {
    private GameJump() {}

    /** Server thread only: true during ServerLevel.tickTime's own +1 setGameTime. */
    private static boolean ownStep;

    public static void ownStep(boolean on) {
        ownStep = on;
    }

    /** Called before PrimaryLevelData.setGameTime writes the field; computes delta from the
     * caller's visible time and updates the calling region immediately. */
    public static void set(Object data, long real, long time) {
        Thread t = Thread.currentThread();
        if (ownStep && t == RegionData.serverThread) return;
        Global g = Global.current();
        if (g == null) return;
        RegionData d = RegionData.current();
        boolean mine = d != null && sameClock(d.fl.level, data, g);
        long delta = time - (mine ? d.shown() : real);
        if (delta == 0) return;
        for (ServerLevel level : g.server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl != null && sameClock(level, data, g)) fl.clock.jump(delta);
        }
        if (mine) d.fl.clock.follow(d.region.clock());
    }

    private static boolean sameClock(ServerLevel level, Object data, Global g) {
        Object own = level.getLevelData();
        return own == data || (own instanceof DerivedLevelData && data == g.server.getWorldData().overworldData());
    }
}
