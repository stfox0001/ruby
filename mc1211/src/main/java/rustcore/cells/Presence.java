package rustcore.cells;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;

/**
 * Where the visible entities of a level stood when a wave began, by class. A typed search (for golems, turtles, wolves...) that would
 * leave its cell needs no stop when no entity of that class had its bounding box within MARGIN blocks of the box: the original would find nothing either,
 * unless one of them crossed MARGIN blocks during the wave, which the same search in another order could also miss. Any entity that
 * becomes visible during the wave (added, loaded, or moved into a visible section) turns this off until the next wave.
 *
 * <p>Free regions (rustcore.region.FreeCells): each wave has a presence of its own, made from every loaded entity on the land of its
 * region (tick list or not), and it
 * answers only for boxes that lie, with the margin, on the land of that region; other regions run on their own threads meanwhile.
 */
public final class Presence {
    /** Blocks an entity of another cell may move during one wave and still be counted. */
    private static final double MARGIN = 16;
    private static volatile Presence now;
    static final LongAdder SKIPPED = new LongAdder();

    private final Class<?>[] types;
    /** Bounding boxes: the original search matches by box, not by position (big mod entities reach far from their feet). */
    private final double[] x0, y0, z0, x1, y1, z1;
    private final int n;
    private final ConcurrentHashMap<Class<?>, double[]> byBase = new ConcurrentHashMap<>();
    private volatile boolean dirty;
    /** Free regions: becomes visible anywhere (any thread) bumps this; a presence made before is then dirty. */
    private static final java.util.concurrent.atomic.AtomicInteger CHANGES = new java.util.concurrent.atomic.AtomicInteger();
    private int changesAtStart = CHANGES.get();
    /**
     * Free regions (C2): CHANGES when the entity unit of the region on this thread began, before its players ticked. The presence made
     * next on this thread counts changes from then on, so an entity added by a player of this tick (or by anything else since the unit
     * began) turns the presence off; the list it is made from was taken at that time.
     */
    private static final ThreadLocal<Integer> UNIT = new ThreadLocal<>();
    /** Free regions: true when a box lies on the own region. Null in the barrier prototype (the whole level). */
    private java.util.function.Predicate<AABB> inside;

    /**
     * Free regions: the presence of one wave, from the entities of its region, on the region's own thread. all null: the complete set
     * is not known, and this presence never answers absent.
     */
    public static Presence of(List<Entity> all, java.util.function.Predicate<AABB> inside) {
        Presence p = new Presence(all == null ? List.of() : all);
        p.inside = inside;
        if (all == null) p.dirty = true;
        Integer since = UNIT.get();
        UNIT.remove();
        if (since != null) p.changesAtStart = since;
        return p;
    }

    /** Free regions, on the region's own thread at the start of its region tick, before anything of the tick runs (C2). */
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

    /** Server thread, before a wave. */
    public static void take(ServerLevel level) {
        List<Entity> all = new ArrayList<>();
        level.getAllEntities().forEach(all::add);
        now = new Presence(all);
    }

    public static void end() {
        now = null;
    }

    /** During a wave, from the hooks: an entity became visible. Free regions: at any time (C2), so that a presence counts additions since its unit began. */
    public static void changed() {
        Presence p = now;
        if (p != null) p.dirty = true;
        if (rustcore.region.FreeCells.ON) CHANGES.incrementAndGet();
    }

    /** True when the original search could not find anything of this class in the box. */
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
        // An entity counts when its box reaches into the search box grown by MARGIN.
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
