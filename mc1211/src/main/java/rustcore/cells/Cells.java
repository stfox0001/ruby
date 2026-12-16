package rustcore.cells;

import java.lang.reflect.Field;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.lighting.DynamicGraphMinFixedPoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import rustcore.mixin.cells.GraphAccess;

/**
 * Settings and counters of the cells. The cells themselves run in {@code rustcore.region.Phase.cells}, on the gate and the hooks of
 * the barrier prototype: a cell is a region of the prototype whose land is a rectangle of chunks instead of the land nearest to a group.
 *
 * <p>Gap. An entity is ticked in a cell only if it stands at least {@link #BAND} (4) blocks from every cut, so two entities ticked at the
 * same time stand at least 8 blocks apart, and cuts lie on chunk borders, so every entity section belongs to one cell. What an entity
 * tick touches every tick without a hook stays within about 4 blocks: movement of at most 1 to 3 blocks per tick (every step into
 * foreign land holds anyway), melee reach under 3 blocks, item pickup 1 block around the box, pushing 0.2 blocks, plus the 2 blocks of
 * margin the section search adds. Explosions always stop all cells. Searches that reach further (the skeleton's look for wolves at
 * 6, targets at 16 to 64) either find nothing of their class near (Presence: answered at once) or stop the others through the search
 * hook. Path search (follow range + 8) only reads blocks, and blocks change only while all cells stand still. So the gap does not make
 * cells safe, the hooks do; the gap only keeps the number of stops low. Measured on the dense horde (cells-alt.sh): band 8 was slower than 4; band 3 was only tried before Presence existed.
 *
 * <p>Cuts follow the measured tick time of each entity (smoothed, see {@link #measured}), not the number of entities, and the heaviest cell
 * starts first. Later waves need only {@link #MIN_LATE} entities per cell, so fewer band entities are left for the serial end.
 *
 * <p>What cannot be split. (1) One chunk column is the smallest cell: entity sections, chunk owners and every hook work per chunk, and the
 * entities of a dense horde in one chunk push and hit each other every tick. (2) Where two cuts cross, the square of 2 x BAND blocks
 * around the crossing lies in the band of both, and no later cut on a chunk border can separate it; when the players stand near a chunk
 * corner, the heart of the horde stands exactly there and is ticked on one thread at the end. A cell that holds the whole corner instead
 * (2 x 2 chunks) holds most of the horde too; played through offline that was not faster. The report shows both limits:
 * densestChunkShare, and serialShare with strip.
 */
public final class Cells {
    static final Logger LOG = LoggerFactory.getLogger("ruby");

    /** Half the gap between two cells, in blocks. */
    public static final double BAND = Double.parseDouble(System.getProperty(rustcore.RubyProperties.key("ruby.cells.band"), "4"));
    /** Most cells in one wave; never more than the region workers. */
    public static final int MAX = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.max"), 12);
    /** Waves of cells per tick; what is left after the last one is ticked on the region's own thread. */
    public static final int WAVES = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.waves"), 3);
    /** Fewest entities a cell must have, or it is not cut off. */
    public static final int MIN = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.min"), 32);
    /** The same for the later waves. They tick what stood in the bands of the waves before, which are few entities spread along the cuts. */
    public static final int MIN_LATE = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.minLate"), 8);
    /** Weight of the newest measure in the smoothed work of an entity. */
    private static final float SMOOTH = 0.3f;
    /** Every this many ticks the report measures how much work stands in the heaviest chunk. */
    private static final int DENSEST_EVERY = 10;
    /** An entity that touched another cell stays on the region's own thread for this many ticks. The prototype uses 200 between regions. */
    public static final int TOUCHED_TICKS = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.touchedTicks"), 40);

    /** Sums since the last report. Written by the server thread, except the quiet counters. */
    private static Window window = new Window();
    private static final LongAdder QUIET_MOVES = new LongAdder(), QUIET_POI = new LongAdder(), QUIET_VILLAGE = new LongAdder();
    private static String last = "[ruby] cells: no report yet";
    private static Field tracker;
    private static boolean trackerMissing;

    private Cells() {}

    /** Sums of one report window. All times in nanoseconds. */
    public static final class Window {
        long ticks, refusedFew, refusedCut, waves, cells, entities, inCells, threads, busyThreads;
        long phase, players, build, parallel, serial, sum, longest, stop, waited;
        /** Of wave 0: predicted work of the heaviest cell over the predicted work of all cells, summed over the waves 0. */
        double firstShare;
        long firstWaves;
        /** Samples of the heaviest chunk column: share of all work, and occupied chunks. */
        double densest;
        long chunks, densestSamples;
        final long[] serialBy = new long[8];
        String[] serialNames = new String[0];
        String lastCuts = "";
    }

    // Counting, from Phase.

    /** Smoothed work of an entity, from the thread that ticked it. */
    public static void measured(rustcore.region.Owned entity, long nanos) {
        float now = Math.max(1, nanos), before = entity.rustcore$cost();
        entity.rustcore$cost(before <= 0 ? now : before + SMOOTH * (now - before));
    }

    /** Whether the report wants the heaviest chunk in this tick. */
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

    /** The first wave of a tick: how even the cut was by the measured work. */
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

    /** Searches that left their cell, by the half width of the box: under 2, 4, 8, 16, 32 blocks and more. */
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

    /**
     * True when the village distances of the POI manager have work queued, so that sectionsToVillage would change them. Without work it
     * only reads a map that changes only while all cells stand still.
     */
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

    // Dumps of the positions and work of one wave 0, for offline tuning of the cuts (command rustcore cells dump <name>).

    private static String dumpName;
    private static int dumpLeft;

    /** The next 5 cut levels, 20 ticks apart, are written to cells-dump-<name>-<n>.txt as lines "x z work". */
    public static void dump(String name) {
        dumpName = name.replaceAll("[^A-Za-z0-9_-]", "_");
        dumpLeft = 5;
    }

    /** Server thread, at wave 0. */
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

    // Reports.

    private static String ms(String name, long nanos, long ticks) {
        return String.format(Locale.ROOT, " %s=%.2f", name, nanos / 1e6 / Math.max(1, ticks));
    }

    private static String each(String name, double value, long ticks) {
        return String.format(Locale.ROOT, " %s=%.2f", name, value / Math.max(1, ticks));
    }

    /**
     * Numbers per server tick. threads: threads busy with real work on average while waves run (sum of cell times / wall time of the waves).
     * busyThreads: threads that got a cell. phaseThreads: the same over the whole entity phase, counting the parts outside the waves as one thread. longest: the longest cell of each wave, summed over the waves. serialShare: part of the entity
     * phase outside the waves (players, building cells, the left over entities). Fallbacks: ticks without cells, by reason.
     * limits: heaviestCellShare is the planned work of the heaviest cell of the first wave over all its work; densestChunkShare is the
     * share of all work in the heaviest chunk column, and chunkBound = 1 / that share is the most threads any cut of chunks could give.
     */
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
        // Limits: heaviest cell of wave 0 by plan, and the heaviest chunk, which no cut can make smaller.
        double first = w.firstShare / Math.max(1, w.firstWaves), dense = w.densest / Math.max(1, w.densestSamples);
        out.append(String.format(Locale.ROOT, " limits[ heaviestCellShare=%.1f%% densestChunkShare=%.1f%% chunkBound=%.2f occupiedChunks=%.1f ]", 100 * first, 100 * dense,
            dense > 0 ? 1 / dense : 0, (double) w.chunks / Math.max(1, w.densestSamples)));
        return out.toString();
    }

    /** Logs and starts a new window. ticks is the number of server ticks of the window. */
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
