package rustcore.free;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.DerivedLevelData;

/**
 * The game time set from outside the level's own +1 per tick (a mod, a test tool jumping to 100000): the region clocks follow it as the
 * original's single clock would (Clock.jump). Without this, region ticks kept showing their old time (GameTimeMixin) and only crept
 * towards the new one through the lag spread of Clock.tick, so game time throttles such as MeleeAttackGoal.canUse (every 20 ticks)
 * fired on other ticks than in the original.
 *
 * <p>From the next tick on every region shows the time the original would show; a set inside a region tick also shows at once to the
 * rest of that tick (the calling region follows here). Other regions ticking in parallel at that moment follow at the start of their
 * next tick, and land changes make their regions follow first (FreeLevel).
 */
public final class GameJump {
    private GameJump() {}

    /** Server thread only: inside ServerLevel.tickTime, up to its own setGameTime (ServerLevelMixin). */
    private static boolean ownStep;

    public static void ownStep(boolean on) {
        ownStep = on;
    }

    /**
     * PrimaryLevelData.setGameTime(time), before the field is written; real is the field's value. The jump is measured from the time
     * the caller sees (its region's shown time inside a region tick), so the caller reads back exactly what it set.
     */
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

    /** Whether this level's game time is the given data's: its own, or the overworld's through DerivedLevelData (all vanilla levels). */
    private static boolean sameClock(ServerLevel level, Object data, Global g) {
        Object own = level.getLevelData();
        return own == data || (own instanceof DerivedLevelData && data == g.server.getWorldData().overworldData());
    }
}
