package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;

/**
 * Part 1e, ServerLevel.sendBlockUpdated on a region thread (rustcore.mixin.free.ServerLevelMixin): which navigations recompute their
 * path for a collision-changing block update.
 *
 * <p>The mobs are those of the level's navigatingMobs whose zone is the calling thread's region, exactly as before. They are found the
 * cheaper way: the region's own entity list (RegionData.ents, which holds an entity exactly while its zone is that region:
 * RegionTickList.add/remove, FreeLevel.transfer, ended and move change both together) is walked with a lookup in navigatingMobs when it
 * is the smaller of the two; otherwise navigatingMobs is walked with the zone test. Both give the same set of mobs. The order of the
 * shouldRecomputePath and recomputePath calls among them is the list's order instead of the concurrent set's; neither is the original's
 * (an ObjectOpenHashSet over the whole level), and recomputePath only writes the mob's own navigation (path, timeLastRecompute,
 * hasDelayedRecomputation) and reads blocks through getChunkNow (PathNavigationRegion: no chunk load, no random), so the outcome does
 * not depend on the order. All shouldRecomputePath calls still come before the first recomputePath, as in the original.
 */
public final class Navigating {
    private Navigating() {}

    /**
     * Must the caller use {@link #affected} instead of the original's walk over the whole level (or an optimisation mod's)? On a region
     * thread, and on the Server thread while other regions may tick (a chunk step between two windows): their mobs may change their
     * paths right now. False in the window, in lockstep and without region threads.
     */
    public static boolean onlyOwn() {
        return Threads.onRegionThread() || Global.stepOnServer();
    }

    /** With {@link #onlyOwn}: on a region thread its region; in a step the owner of pos, which the step holds. */
    public static RegionData zone(FreeLevel fl, BlockPos pos) {
        return Threads.onRegionThread() ? RegionData.current() : fl.zoneAt(pos);
    }

    public static List<PathNavigation> affected(Set<Mob> navigating, BlockPos pos, RegionData own) {
        List<PathNavigation> list = new ArrayList<>();
        if (own != null && own.ents.size() < navigating.size()) {
            // The candidates first, without calls into mob code, so nothing can change the list while it is walked.
            List<Mob> mobs = new ArrayList<>();
            for (Entity e : own.ents.values()) {
                if (e instanceof Mob m && ((FreeEntity) m).rustcore$zone() == own && navigating.contains(m)) mobs.add(m);
            }
            for (Mob mob : mobs) {
                PathNavigation nav = mob.getNavigation();
                if (nav.shouldRecomputePath(pos)) list.add(nav);
            }
            return list;
        }
        for (Mob mob : navigating) {
            if (((FreeEntity) mob).rustcore$zone() != own) continue;
            PathNavigation nav = mob.getNavigation();
            if (nav.shouldRecomputePath(pos)) list.add(nav);
        }
        return list;
    }
}
