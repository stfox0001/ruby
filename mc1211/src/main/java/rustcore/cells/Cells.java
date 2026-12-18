package rustcore.cells;

import java.lang.reflect.Field;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.lighting.DynamicGraphMinFixedPoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import rustcore.mixin.cells.GraphAccess;

/** Configures and reports metrics for parallel entity cell waves.
 * Isolation hooks provide safety; chunk-aligned cuts and buffer bands reduce contention. */
public final class Cells {
    static final Logger LOG = LoggerFactory.getLogger("ruby");

    /** Half-width of the buffer band around each cut, in blocks. */
    public static final double BAND = Double.parseDouble(System.getProperty(rustcore.RubyProperties.key("ruby.cells.band"), "4"));
    public static final int MAX = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.max"), 12);
    /** Maximum cell waves per tick; remaining entities run serially on the region thread. */
    public static final int WAVES = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.waves"), 3);
    public static final int MIN = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.min"), 32);
    public static final int MIN_LATE = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.minLate"), 8);
    private static final float SMOOTH = 0.3f;
    private static final int DENSEST_EVERY = 10;
    /** Ticks an entity stays serial after touching another cell. */
    public static final int TOUCHED_TICKS = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.touchedTicks"), 40);

    /** Current report window; mutated on the server thread except for the LongAdder counters. */
    private static Window window = new Window();
    private static final LongAdder QUIET_MOVES = new LongAdder(), QUIET_POI = new LongAdder(), QUIET_VILLAGE = new LongAdder();
    private static String last = "[ruby] cells: no report yet";
    private static Field tracker;
    private static boolean trackerMissing;

    private Cells() {}

    public static final class Window {
        long ticks, refusedFew, refusedCut, waves, cells, entities, inCells, threads, busyThreads;
        long phase, players, build, parallel, serial, sum, longest, stop, waited;
        double firstShare;
        long firstWaves;
        double densest;
        long chunks, densestSamples;
        final long[] serialBy = new long[8];
        String[] serialNames = new String[0];
        String lastCuts = "";
    }

    /** Updates the smoothed per-entity tick cost from the thread that ticked it. */
    public static void measured(rustcore.region.Owned entity, long nanos) {
        float now = Math.max(1, nanos), before = entity.rustcore$cost();
        entity.rustcore$cost(before <= 0 ? now : before + SMOOTH * (now - before));
    }

    public static boolean sampleDensest(long tick) {
        return tick % DENSEST_EVERY == 0;
    }

    public static void densest(double share, int chunks) {
        window.densest += share;
        window.chunks += chunks;
        window.densestSamples++;
    }

    public static void tick(long entities) {
        window.ticks++;
        window.entities += entities;
    }

    public static void refused(CellMap.Refused why) {
        if (why == CellMap.Refused.FEW) window.refusedFew++;
        else window.refusedCut++;
    }

    public static void wave(CellMap map, int[] given, long build, long wall, long sum, long longest, int threads, long stop, long waited) {
        Window w = window;
        w.waves++;
        w.cells += map.count;
        for (int g : given) w.inCells += g;
        w.build += build;
        w.parallel += wall;
        w.sum += sum;
        w.longest += longest;
        w.threads += threads;
        w.busyThreads += Math.min(threads, map.count);
        w.stop += stop;
        w.waited += waited;
        w.lastCuts = map.describe();
    }

    public static void firstWave(CellMap map) {
        double all = 0, most = 0;
        for (int i = 0; i < map.count; i++) {
            all += map.work(i);
            most = Math.max(most, map.work(i));
        }
        if (all <= 0) return;
        window.firstShare += most / all;
        window.firstWaves++;
    }

    public static void end(long phase, long players, long serial, String[] names, int[] serialBy) {
        Window w = window;
        w.phase += phase;
        w.players += players;
        w.serial += serial;
        w.serialNames = names;
        for (int i = 0; i < serialBy.length && i < w.serialBy.length; i++) w.serialBy[i] += serialBy[i];
    }

    private static final LongAdder[] CROSSED = {new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder()};

    public static void searchCrossed(net.minecraft.world.phys.AABB box) {
        double half = Math.max(box.getXsize(), box.getZsize()) / 2;
        int i = half < 2 ? 0 : half < 4 ? 1 : half < 8 ? 2 : half < 16 ? 3 : half < 32 ? 4 : 5;
        CROSSED[i].increment();
    }

    public static void quietMove() {
        QUIET_MOVES.increment();
    }

    public static void quietPoi() {
        QUIET_POI.increment();
    }

    /** True when PoiManager's village distance tracker has queued work so sectionsToVillage would mutate it;
     * otherwise it only reads state that mutates while cells are stopped. */
    public static boolean villageBusy(PoiManager poi) {
        if (tracker == null && !trackerMissing) {
            for (Field f : PoiManager.class.getDeclaredFields()) {
                if (DynamicGraphMinFixedPoint.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    tracker = f;
                }
            }
            if (tracker == null) {
                trackerMissing = true;
                LOG.warn("[ruby] cells: the village distance tracker of PoiManager was not found, every village check stops the other cells");
            }
        }
        if (tracker == null) return true;
        try {
            boolean busy = ((GraphAccess) tracker.get(poi)).rustcore$hasWork();
            if (!busy) QUIET_VILLAGE.increment();
            return busy;
        } catch (IllegalAccessException | ClassCastException e) {
            return true;
        }
    }

    private static String dumpName;
    private static int dumpLeft;

    public static void dump(String name) {
        dumpName = name.replaceAll("[^A-Za-z0-9_-]", "_");
        dumpLeft = 5;
    }

    public static void maybeDump(long tick, double[] xs, double[] zs, double[] ws, int n) {
        if (dumpLeft <= 0 || tick % 20 != 0) return;
        StringBuilder out = new StringBuilder(n * 32);
        for (int i = 0; i < n; i++) out.append(String.format(Locale.ROOT, "%.2f %.2f %.0f%n", xs[i], zs[i], ws[i]));
        java.nio.file.Path file = java.nio.file.Path.of("cells-dump-" + dumpName + "-" + (5 - dumpLeft) + ".txt");
        dumpLeft--;
        try {
            java.nio.file.Files.writeString(file, out);
            LOG.info("[ruby] cells dump: {} entities to {}", n, file.toAbsolutePath());
        } catch (java.io.IOException e) {
            LOG.warn("[ruby] cells dump failed", e);
        }
    }


    private static String ms(String name, long nanos, long ticks) {
        return String.format(Locale.ROOT, " %s=%.2f", name, nanos / 1e6 / Math.max(1, ticks));
    }

    private static String each(String name, double value, long ticks) {
        return String.format(Locale.ROOT, " %s=%.2f", name, value / Math.max(1, ticks));
    }

    /** Formats per-tick cell wave statistics for the given window. */
    public static String text(long ticks, Window w) {
        StringBuilder out = new StringBuilder("[ruby] cells ticks=").append(ticks);
        out.append(ms("phase", w.phase, ticks)).append(each("entities", w.entities, ticks)).append(each("waves", w.waves, ticks));
        out.append(String.format(Locale.ROOT, " cellsPerWave=%.2f", (double) w.cells / Math.max(1, w.waves)));
        out.append(String.format(Locale.ROOT, " threads=%.2f busyThreads=%.2f", (double) w.sum / Math.max(1, w.parallel), (double) w.busyThreads / Math.max(1, w.waves)));
        out.append(String.format(Locale.ROOT, " phaseThreads=%.2f", (double) (w.sum + w.phase - w.parallel) / Math.max(1, w.phase)));
        out.append(ms("wavesMs", w.parallel, ticks)).append(ms("sum", w.sum, ticks)).append(ms("longest", w.longest, ticks));
        out.append(ms("players", w.players, ticks)).append(ms("build", w.build, ticks)).append(ms("serial", w.serial, ticks));
        out.append(ms("stop", w.stop, ticks)).append(ms("waited", w.waited, ticks));
        out.append(String.format(Locale.ROOT, " serialShare=%.1f%%", 100.0 * (w.phase - w.parallel) / Math.max(1, w.phase)));
        out.append(each("inCells", w.inCells, ticks)).append(" serial[");
        for (int i = 0; i < w.serialNames.length; i++) if (w.serialBy[i] > 0) out.append(each(w.serialNames[i], w.serialBy[i], ticks));
        out.append(" ] fallback[ few=").append(w.refusedFew).append(" noCut=").append(w.refusedCut).append(" ]");
        out.append(" quiet[ moves=").append(QUIET_MOVES.sumThenReset()).append(" poi=").append(QUIET_POI.sumThenReset()).append(" village=").append(QUIET_VILLAGE.sumThenReset()).append(" absentSearches=").append(Presence.SKIPPED.sumThenReset()).append(" ]");
        out.append(" crossedSearches[");
        for (LongAdder a : CROSSED) out.append(' ').append(a.sumThenReset());
        out.append(" ]");
        out.append(" cuts[ ").append(w.lastCuts).append(" ]");
        out.append(Plan.text());
        double first = w.firstShare / Math.max(1, w.firstWaves), dense = w.densest / Math.max(1, w.densestSamples);
        out.append(String.format(Locale.ROOT, " limits[ heaviestCellShare=%.1f%% densestChunkShare=%.1f%% chunkBound=%.2f occupiedChunks=%.1f ]", 100 * first, 100 * dense,
            dense > 0 ? 1 / dense : 0, (double) w.chunks / Math.max(1, w.densestSamples)));
        return out.toString();
    }

    /** Logs the current window summary and resets counters. */
    public static void report(long ticks) {
        Window w = window;
        window = new Window();
        if (w.ticks == 0 && w.refusedFew + w.refusedCut == 0) return;
        last = text(ticks, w);
        LOG.info(last);
    }

    public static String last() {
        return last;
    }

    public static void reset() {
        window = new Window();
    }
}
