package rustcore.cells;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;

/** Snapshots entity bounding boxes by class to skip typed searches without stopping sibling cells;
 * invalidated on any visible entity addition, and declined in free mode if the inflated box leaves the region. */
public final class Presence {
    private static final double MARGIN = 16;
    private static volatile Presence now;
    static final LongAdder SKIPPED = new LongAdder();

    private final Class<?>[] types;
    private final double[] x0, y0, z0, x1, y1, z1;
    private final int n;
    private final ConcurrentHashMap<Class<?>, double[]> byBase = new ConcurrentHashMap<>();
    private volatile boolean dirty;
    /** Bumped on any visible entity addition in free mode to invalidate earlier snapshots. */
    private static final java.util.concurrent.atomic.AtomicInteger CHANGES = new java.util.concurrent.atomic.AtomicInteger();
    private int changesAtStart = CHANGES.get();
    private static final ThreadLocal<Integer> UNIT = new ThreadLocal<>();
    private java.util.function.Predicate<AABB> inside;

    /** Creates a free-mode wave snapshot on the region thread; null list disables absent answers. */
    public static Presence of(List<Entity> all, java.util.function.Predicate<AABB> inside) {
        Presence p = new Presence(all == null ? List.of() : all);
        p.inside = inside;
        if (all == null) p.dirty = true;
        Integer since = UNIT.get();
        UNIT.remove();
        if (since != null) p.changesAtStart = since;
        return p;
    }

    /** Records CHANGES at the start of a free-mode region tick before anything runs. */
    public static void unit() {
        UNIT.set(CHANGES.get());
    }

    private Presence(List<Entity> all) {
        n = all.size();
        types = new Class<?>[n];
        x0 = new double[n];
        y0 = new double[n];
        z0 = new double[n];
        x1 = new double[n];
        y1 = new double[n];
        z1 = new double[n];
        for (int i = 0; i < n; i++) {
            Entity e = all.get(i);
            types[i] = e.getClass();
            AABB b = e.getBoundingBox();
            x0[i] = b.minX;
            y0[i] = b.minY;
            z0[i] = b.minZ;
            x1[i] = b.maxX;
            y1[i] = b.maxY;
            z1[i] = b.maxZ;
        }
    }

    public static void take(ServerLevel level) {
        List<Entity> all = new ArrayList<>();
        level.getAllEntities().forEach(all::add);
        now = new Presence(all);
    }

    public static void end() {
        now = null;
    }

    /** Marks active snapshots dirty when an entity becomes visible. */
    public static void changed() {
        Presence p = now;
        if (p != null) p.dirty = true;
        if (rustcore.region.FreeCells.ON) CHANGES.incrementAndGet();
    }

    /** Returns true if vanilla could not find any entity of this class in box (accounting for movement margin). */
    public static boolean absent(Class<?> base, AABB box) {
        Presence p = now;
        if (rustcore.region.FreeCells.ON) {
            rustcore.region.Region r = rustcore.region.Phase.region();
            p = r == null ? null : r.presence();
            if (p == null || p.changesAtStart != CHANGES.get() || !p.inside.test(box.inflate(MARGIN))) return false;
        }
        if (p == null || p.dirty || base == Entity.class) return false;
        double[] at = p.byBase.computeIfAbsent(base, p::positions);
        double x0 = box.minX - MARGIN, x1 = box.maxX + MARGIN, y0 = box.minY - MARGIN, y1 = box.maxY + MARGIN, z0 = box.minZ - MARGIN, z1 = box.maxZ + MARGIN;
        for (int i = 0; i < at.length; i += 6) {
            if (at[i + 3] >= x0 && at[i] <= x1 && at[i + 4] >= y0 && at[i + 1] <= y1 && at[i + 5] >= z0 && at[i + 2] <= z1) return false;
        }
        SKIPPED.increment();
        return true;
    }

    private double[] positions(Class<?> base) {
        int count = 0;
        for (int i = 0; i < n; i++) if (base.isAssignableFrom(types[i])) count++;
        double[] at = new double[count * 6];
        int k = 0;
        for (int i = 0; i < n; i++) {
            if (!base.isAssignableFrom(types[i])) continue;
            at[k++] = x0[i];
            at[k++] = y0[i];
            at[k++] = z0[i];
            at[k++] = x1[i];
            at[k++] = y1[i];
            at[k++] = z1[i];
        }
        return at;
    }
}
