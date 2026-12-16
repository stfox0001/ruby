package rustcore.free;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import net.minecraft.world.level.Level;

/**
 * R8 (Forge): Level.captureBlockSnapshots, capturedBlockSnapshots and restoringBlockSnapshots are fields of the whole level, set by
 * ForgeHooks.onPlaceItemIntoWorld around Item.useOn and read by Level.setBlock, LevelChunk.setBlockState and Block.popResource /
 * popExperience. In the original only the Server thread changes blocks, so a capture covers one call stack on one level. Region
 * threads place at the same time, so each region thread keeps the three per level here (rustcore.mixin.free.forge.Snap*Mixin, free
 * mode only); every other thread keeps the level's fields. Only the owning thread touches its states.
 */
public final class Snapshots {
    public boolean capture, restoring;
    /** Holds net.minecraftforge.common.util.BlockSnapshot (Forge class, not visible here). */
    public final ArrayList<Object> captured = new ArrayList<>();
    /** Weak, so a level a mod unloads at runtime is not kept alive by the region threads that once changed blocks in it (SNAP). */
    private final WeakReference<Level> level;
    private Snapshots next;

    private Snapshots(Level level, Snapshots next) {
        this.level = new WeakReference<>(level);
        this.next = next;
    }

    /** The state of this region thread for the level, or null off region threads (then the level's own fields count). */
    public static Snapshots of(Level level) {
        if (!(Thread.currentThread() instanceof RegionThread t)) return null;
        Snapshots prev = null;
        for (Snapshots s = t.snapshots; s != null; s = s.next) {
            Level l = s.level.get();
            if (l == level) return s;
            if (l != null) prev = s;
            else if (prev == null) t.snapshots = s.next; // level collected: drop its state
            else prev.next = s.next;
        }
        return t.snapshots = new Snapshots(level, t.snapshots);
    }
}
