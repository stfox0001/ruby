package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;

/** Recomputes paths only for navigating mobs owned by the region, walking the smaller of the two equivalent sets.
 * Keep all shouldRecomputePath calls before any recompute. Reordering within either pass is safe because recompute changes only that mob
 * and reads already loaded chunks without drawing random. */
public final class Navigating {
    private Navigating() {}

    /** Must the caller use {@link #affected} instead of the original's walk over the whole level (or an optimisation mod's)? On a region
     * thread, and on the Server thread while other regions may tick (a chunk step between two windows): their mobs may change their
     * paths right now. False in the window, in lockstep and without region threads. */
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
