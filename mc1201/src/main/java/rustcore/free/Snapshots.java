package rustcore.free;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import net.minecraft.world.level.Level;

/** Per-region-thread Forge block-snapshot capture state per level (owned exclusively by its
 * thread); non-region threads keep using Level's own fields. */
public final class Snapshots {
    public boolean capture, restoring;
    public final ArrayList<Object> captured = new ArrayList<>();
    /** Weak reference so unloaded levels are not retained by region threads. */
    private final WeakReference<Level> level;
    private Snapshots next;

    private Snapshots(Level level, Snapshots next) {
        this.level = new WeakReference<>(level);
        this.next = next;
    }

    /** Returns this region thread's snapshot state for level, or null off region threads. */
    public static Snapshots of(Level level) {
        if (!(Thread.currentThread() instanceof RegionThread t)) return null;
        Snapshots prev = null;
        for (Snapshots s = t.snapshots; s != null; s = s.next) {
            Level l = s.level.get();
            if (l == level) return s;
            if (l != null) prev = s;
            else if (prev == null) t.snapshots = s.next;
            else prev.next = s.next;
        }
        return t.snapshots = new Snapshots(level, t.snapshots);
    }
}
