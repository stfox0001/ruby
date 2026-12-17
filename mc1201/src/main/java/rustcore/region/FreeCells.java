package rustcore.region;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import rustcore.cells.CellMap;
import rustcore.cells.Cells;
import rustcore.cells.Plan;
import rustcore.cells.Presence;

/**
 * Cells inside a free region: -Druby.regions=free (mode free) with -Druby.cells=on.
 *
 * <p>A busy region cuts its entity phase into cells as the barrier prototype does (Phase.cells): players first, then up to Cells.WAVES
 * waves; each wave cuts the entities into rectangles of chunks, and those at least Cells.BAND blocks from every cut run at the same time,
 * with a barrier at the end of the wave. The cells use the gate (Gate) and the hooks of the prototype: whatever an entity does that another
 * cell could see stops the other cells first. What is left after the last wave, entities with a reason of their own (touched another cell,
 * ridden, linked to something elsewhere) and entities near the land of another free region run after the waves on the region's own
 * thread, in their order.
 *
 * <p>Who runs the cells: the region's own pool thread, which took the region tick, and idle pool threads that the scheduler lends
 * ({@link #help}). A region tick that is due goes before helping: a thread picks it first, a helper stops after its current cell when one
 * is due, and helpers and the threads of the waves leave one pool thread free. Among open waves the one whose region is furthest behind
 * its ideal start gets helpers first. The whole wave is inside the entity unit of the region (gate of the
 * free regions), so nobody enters the region while its cells run. A cell that must touch another free region (enter, STOP, chunk load)
 * first stops the other cells of its wave (Why.FREE) and then acts with the region's own context.
 *
 * <p>Several regions may run waves at the same time: each wave has its own gate, phase number and presence. Without -Druby.cells=on
 * none of this is loaded and the free regions tick exactly as before.
 */
public final class FreeCells {
    public static final boolean ON = Hooks.CELLS_IN_FREE;
    /** Entities closer than this to the land of another free region run on the region's own thread after the waves. */
    public static final int BORDER = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.freeBorder"), 24);

    /** A pool thread of the free regions (rustcore.free.RegionThread). */
    public interface Worker {
        /** The cell this thread runs now, or null. */
        Region cell();

        /** Before a cell. host is the pool thread whose region tick opened the wave (this thread itself for the region's own thread). */
        void beginCell(Region cell, Object host);

        void endCell();

        /** A helper asks this between two cells: true when a region tick is due, so the helper should stop helping and take it. */
        boolean regionDue();

        /**
         * On the thread that opened the waves, after a wave ended (every cell done, none open) and
         * before the next one is cut: a safe point where the region's unit may be given back to whoever wants the region. Positions are
         * read again for the next wave's map, and the presence turns itself off when anything became visible meanwhile (Presence.CHANGES).
         */
        default void waveEnd() {}
    }

    /** Sums of one region until its report; written only by the region's own thread. */
    public static final class Tally {
        public long phases, fallbacks, waves, cells, inCells, serialEntities, players;
        /** Entity phase with cells, wall time of the waves, time of all cells, of the longest cell of each wave, on helpers, and the rest. */
        public long phaseNanos, wavesNanos, sumNanos, longestNanos, helperNanos, serialNanos;
        /** Different threads per wave, summed; and the threads seen. */
        public long threadsPerWave;
        public final Set<Thread> threads = new java.util.HashSet<>();
        /** Stops of the cells by reason, and the time cells waited for each other. */
        public final long[] stops = new long[Why.ALL.length];
        public long waitedNanos;
        /** Entities on the region thread after the waves: near another region, by reason of the prototype (Regions.Serial), and still in a band. */
        public long border, band;
        public final long[] serialBy = new long[Regions.Serial.values().length];

        public String text() {
            if (phases == 0) return String.format(Locale.ROOT, "cells none (fallbacks %d)", fallbacks);
            return String.format(Locale.ROOT,
                "cells phases %d, waves/phase %.2f, cells/wave %.2f, inCells %.0f%%, threads/wave %.2f, phase threads %.2f, longest cell %.2f ms/wave, serial share %.0f%%, helper %.1f ms/phase, on %d threads, fallbacks %d",
                phases, (double) waves / phases, (double) cells / Math.max(1, waves), 100.0 * inCells / Math.max(1, inCells + serialEntities),
                (double) threadsPerWave / Math.max(1, waves), (double) (sumNanos + phaseNanos - wavesNanos) / Math.max(1, phaseNanos),
                longestNanos / 1e6 / Math.max(1, waves), 100.0 * (phaseNanos - wavesNanos) / Math.max(1, phaseNanos), helperNanos / 1e6 / phases,
                threads.size(), fallbacks) + stopsText();
        }

        private String stopsText() {
            StringBuilder out = new StringBuilder(String.format(Locale.ROOT, ", waited %.1f ms/phase, stops/phase [", waitedNanos / 1e6 / Math.max(1, phases)));
            Integer[] order = new Integer[stops.length];
            for (int i = 0; i < order.length; i++) order[i] = i;
            Arrays.sort(order, (a, b) -> Long.compare(stops[b], stops[a]));
            for (int k = 0; k < 6 && stops[order[k]] > 0; k++) out.append(String.format(Locale.ROOT, " %s=%.1f", Why.ALL[order[k]].name().toLowerCase(Locale.ROOT), (double) stops[order[k]] / Math.max(1, phases)));
            out.append(" ] serial/phase [ border=").append(String.format(Locale.ROOT, "%.1f", (double) border / Math.max(1, phases))).append(String.format(Locale.ROOT, " band=%.1f", (double) band / Math.max(1, phases)));
            for (Regions.Serial s : Regions.Serial.values()) if (serialBy[s.ordinal()] > 0) out.append(String.format(Locale.ROOT, " %s=%.1f", s.name().toLowerCase(Locale.ROOT), (double) serialBy[s.ordinal()] / Math.max(1, phases)));
            return out.append(" ]").toString();
        }

        public void reset() {
            phases = fallbacks = waves = cells = inCells = serialEntities = players = 0;
            phaseNanos = wavesNanos = sumNanos = longestNanos = helperNanos = serialNanos = threadsPerWave = 0;
            threads.clear();
            Arrays.fill(stops, 0);
            Arrays.fill(serialBy, 0);
            waitedNanos = border = band = 0;
        }
    }

    /** Told when a wave opens, so that idle pool threads come to help (the scheduler sets it). */
    public static volatile Runnable wake = () -> {};
    private static final Object LOCK = new Object();
    private static final List<Wave> OPEN = new ArrayList<>();
    private static int helpers, cap = 1;
    /** Phase numbers of the waves; far from those of the prototype. */
    private static final AtomicInteger NUMBERS = new AtomicInteger(1 << 30);
    // Totals over all regions, for the report.
    static final LongAdder WAVES = new LongAdder(), HELPED = new LongAdder();

    private FreeCells() {}

    private static final class Wave {
        final Gate gate;
        final Region[] order;
        final AtomicInteger next = new AtomicInteger();
        final Object host;
        final long ideal;
        final int max;
        final Set<Thread> threads = ConcurrentHashMap.newKeySet();
        final LongAdder helperNanos = new LongAdder();
        int helpers;

        Wave(Gate gate, Region[] order, Object host, long ideal, int max) {
            this.gate = gate;
            this.order = order;
            this.host = host;
            this.ideal = ideal;
            this.max = max;
        }

        Region take() {
            int i = next.getAndIncrement();
            return i < order.length ? order[i] : null;
        }

        boolean open() {
            return next.get() < order.length;
        }
    }

    /** The pool: at most this many helpers in all waves together (the scheduler keeps the rest for region ticks). */
    public static void helpers(int max) {
        synchronized (LOCK) {
            cap = Math.max(0, max);
        }
    }

    /** True when an open wave would take another helper. Called by the scheduler under its own lock; this lock is taken inside it. */
    public static boolean wanted() {
        synchronized (LOCK) {
            return pick() != null;
        }
    }

    private static Wave pick() {
        // Each open wave also holds the pool thread of its region: with several waves open, fewer helpers, so that one pool thread
        // is always left for region ticks (helpers + hosts <= pool - 1).
        if (helpers >= cap - Math.max(0, OPEN.size() - 1)) return null;
        Wave best = null;
        for (Wave w : OPEN) {
            if (!w.open() || w.helpers >= w.max) continue;
            // The region furthest behind its ideal start first.
            if (best == null || w.ideal < best.ideal) best = w;
        }
        return best;
    }

    /**
     * An idle pool thread runs cells of an open wave until none is left, or until a region tick is due (checked between cells; a cell
     * that runs is never cut). False when there was nothing to do.
     */
    public static boolean help(Worker me) {
        Wave w;
        synchronized (LOCK) {
            w = pick();
            if (w == null) return false;
            w.helpers++;
            helpers++;
        }
        HELPED.increment();
        try {
            for (Region r; (r = w.take()) != null; ) {
                runCell(w, r, me);
                if (me.regionDue()) break;
            }
        } finally {
            synchronized (LOCK) {
                w.helpers--;
                helpers--;
            }
        }
        return true;
    }

    private static void runCell(Wave w, Region r, Worker me) {
        long begin = System.nanoTime();
        Thread t = Thread.currentThread();
        r.thread = t;
        w.threads.add(t);
        me.beginCell(r, w.host);
        try {
            r.tickAll(w.gate.tick);
        } finally {
            me.endCell();
            if (me != w.host) w.helperNanos.add(System.nanoTime() - begin);
            w.gate.done(r);
        }
    }

    /**
     * On the region's own pool thread, inside the entity unit of its tick. todo are the entities of this tick in their order; tick is the
     * consumer to run each with. Returns false, having ticked nothing, when the region is too small to cut or wave 0 gets no cut; the caller then ticks the usual
     * way. visible: every loaded entity a search could find on this region (for the presence). nearBorder: entities to keep on this thread
     * because another free region is near. inside: whether a box lies on this region.
     */
    public static boolean run(ServerLevel level, List<Entity> todo, List<Entity> visible, Consumer<Entity> tick, long ideal, RandomSource seeds, Predicate<Entity> nearBorder,
        Predicate<AABB> inside, Tally tally) {
        if (!(Thread.currentThread() instanceof Worker me)) return false;
        long begin = System.nanoTime();
        List<Entity> players = new ArrayList<>(), wave = new ArrayList<>(todo.size()), left = new ArrayList<>();
        for (Entity e : todo) {
            if (e instanceof ServerPlayer) players.add(e);
            else wave.add(e);
        }
        int maxCells;
        boolean alone;
        synchronized (LOCK) {
            maxCells = Math.min(Cells.MAX, Math.max(2, cap + 1));
            // A pool of 1-2 threads has no helper at all (cap 0): the cells would only run one after the other on this thread, with
            // players first and the near-border split reordering the tick, so the caller ticks the list in order instead.
            alone = cap == 0;
        }
        if (alone || wave.size() < 2 * Cells.MIN) {
            tally.fallbacks++;
            return false;
        }
        // Before anything is ticked, ask whether wave 0 gets a cut at all. If not, return false so that the caller ticks todo in its own
        // order; otherwise players-first and the near-border split would reorder the whole entity tick although no cell runs.
        Plan.Choice choice = Plan.choice();
        CellMap first;
        {
            List<Entity> trial = new ArrayList<>(wave.size());
            for (Entity e : wave) if (!nearBorder.test(rootOf(e))) trial.add(e);
            int n = trial.size();
            double[] xs = new double[n], zs = new double[n], ws = new double[n];
            weigh(trial, xs, zs, ws);
            Plan.offer(level.getGameTime(), xs, zs, ws, n, maxCells, Cells.BAND, Cells.MIN, Cells.MIN_LATE, Cells.WAVES);
            first = n == 0 ? null : CellMap.build(xs, zs, ws, n, maxCells, Cells.BAND, Cells.MIN, choice.price(0), choice.gain(0), new CellMap.Refused[1]);
        }
        if (first == null) {
            tally.fallbacks++;
            return false;
        }
        // Players first, as in the prototype: they belong to no cell, and every hooked change of one stops the other cells.
        for (Entity p : players) tick.accept(p);
        tally.players += players.size();
        // Near another region: after the waves, on this thread. The rest is cut.
        List<Entity> cut = new ArrayList<>(wave.size());
        for (Entity e : wave) {
            if (nearBorder.test(rootOf(e))) left.add(e);
            else cut.add(e);
        }
        wave = cut;
        tally.border += left.size();
        Presence presence = Presence.of(visible, inside);
        boolean any = false;
        for (int w = 0; w < Cells.WAVES && !wave.isEmpty(); w++) {
            CellMap map;
            if (w == 0) {
                // The map asked for above, before the players ran. Safe with the positions of now: divideCells reads owner and reach at
                // each entity's current position, and an entity without the full band goes to the next wave.
                map = first;
            } else {
                int n = wave.size();
                double[] xs = new double[n], zs = new double[n], ws = new double[n];
                weigh(wave, xs, zs, ws);
                map = CellMap.build(xs, zs, ws, n, maxCells, Cells.BAND, Cells.MIN_LATE, choice.price(w), choice.gain(w), new CellMap.Refused[1]);
            }
            if (map == null) break;
            Gate gate = new Gate();
            Regions regions = Regions.cells(level, map);
            regions.number = NUMBERS.incrementAndGet();
            regions.presence = presence;
            regions.regions = new Region[map.count];
            for (int i = 0; i < map.count; i++) regions.regions[i] = new Region(i, regions, gate, seeds.nextLong());
            List<Entity> next = new ArrayList<>();
            regions.divideCells(wave, regions.number, Cells.BAND, next, left, players);
            Region[] order = regions.regions.clone();
            // Heaviest cell first, by the measured work, so that it does not start last.
            Arrays.sort(order, (a, b) -> Double.compare(map.work(b.id), map.work(a.id)));
            long t1 = System.nanoTime();
            Wave wv;
            synchronized (LOCK) {
                wv = new Wave(gate, order, me, ideal, Math.min(order.length - 1, cap));
            }
            together(wv, regions.regions, me, tick);
            long t2 = System.nanoTime();
            any = true;
            WAVES.increment();
            long sum = 0, longest = 0;
            for (Region r : regions.regions) {
                sum += r.nanos;
                longest = Math.max(longest, r.nanos);
                tally.inCells += r.work.size();
                for (int i = 0; i < r.stops.length; i++) tally.stops[i] += r.stops[i];
                tally.waitedNanos += r.waited;
            }
            for (int i = 0; i < regions.reasons.length; i++) tally.serialBy[i] += regions.reasons[i];
            tally.waves++;
            tally.cells += map.count;
            tally.wavesNanos += t2 - t1;
            tally.sumNanos += sum;
            tally.longestNanos += longest;
            tally.helperNanos += wv.helperNanos.sum();
            tally.threadsPerWave += wv.threads.size();
            tally.threads.addAll(wv.threads);
            wave = next;
            me.waveEnd();
        }
        tally.band += wave.size();
        left.addAll(wave);
        long t = System.nanoTime();
        long before = t;
        for (Entity e : left) {
            tick.accept(e);
            long after = System.nanoTime();
            Cells.measured((Owned) e, after - before);
            before = after;
        }
        long end = System.nanoTime();
        tally.serialEntities += left.size();
        tally.serialNanos += end - t;
        if (any) {
            tally.phases++;
            tally.phaseNanos += end - begin;
        } else {
            tally.fallbacks++;
        }
        return true;
    }

    /** Root positions and measured cost (the usual cost where none is measured yet) of the entities, for CellMap.build. */
    /** getRootVehicle, guarded as in Phase.cells: a mod override that throws gives the entity itself; divideCells sends it serial. */
    private static Entity rootOf(Entity e) {
        try {
            return e.getRootVehicle();
        } catch (Throwable thrown) {
            return e;
        }
    }

    private static void weigh(List<Entity> wave, double[] xs, double[] zs, double[] ws) {
        int n = wave.size();
        double known = 0;
        int measured = 0;
        for (int i = 0; i < n; i++) {
            Entity e = wave.get(i), root = rootOf(e);
            xs[i] = root.getX();
            zs[i] = root.getZ();
            ws[i] = ((Owned) e).rustcore$cost();
            if (ws[i] > 0) {
                known += ws[i];
                measured++;
            }
        }
        double usual = measured > 0 ? known / measured : 1;
        for (int i = 0; i < n; i++) if (!(ws[i] > 0)) ws[i] = usual;
    }

    /** Opens the wave, runs cells on this thread until none is left, waits for the helpers at the barrier, closes the wave. */
    private static void together(Wave w, Region[] byNumber, Worker me, Consumer<Entity> tick) {
        w.gate.start(byNumber, w.order, tick);
        synchronized (LOCK) {
            OPEN.add(w);
            Phase.active = true;
            Phase.cellWave = true;
        }
        try {
            wake.run();
            for (Region r; (r = w.take()) != null; ) runCell(w, r, me);
            w.gate.finish(0);
        } finally {
            synchronized (LOCK) {
                OPEN.remove(w);
                if (OPEN.isEmpty()) {
                    Phase.active = false;
                    Phase.cellWave = false;
                }
            }
        }
        Throwable error = w.gate.error();
        // ISOLATE: a throw on a helper thread may leave that thread's own state half set (thread locals, a mixin flag set outside a
        // finally), and the helper goes on working for other regions; such a failure is not isolated (Isolate.mayIsolate refuses a
        // CompletionException) but takes the usual crash path. Without -Druby.isolate=on the throw is passed on unchanged.
        if (error != null && rustcore.free.Isolate.ON && w.gate.failedOn() != Thread.currentThread())
            throw new java.util.concurrent.CompletionException("cell of a free region failed on a helper thread", error);
        if (error != null) FreeCells.<RuntimeException>rethrow(error);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void rethrow(Throwable error) throws T {
        throw (T) error;
    }

    /**
     * Before a pool thread inside a cell uses the region's gate context or shared data of the region: the other cells of its wave stand
     * still until its entity is done. Only Why.FREE (another free region is touched) keeps the entity on the region thread for a while.
     */
    public static void holdForFree(Why why) {
        Region r = Phase.region();
        if (r == null || r.thread == null || !r.cells()) return;
        // Matters of the own region (the tick lists, POI, blocks) stop the other cells as the prototype's Phase.hold does: with the
        // cell's own id as target, so the gate prefers them and marks nobody as touched, and not again when the cell has the stop already.
        // Another free region (FREE), loading and everything else keep ANY, as Phase.holdAll in the prototype.
        if (why == Why.LIST || why == Why.POI || why == Why.BLOCK) {
            if (!r.exclusive()) r.hold(why, r.id);
        } else {
            r.hold(why, Gate.ANY);
        }
    }

    /** One line for the report of the free regions; resets the totals. */
    public static String text() {
        int open;
        synchronized (LOCK) {
            open = OPEN.size();
        }
        return String.format(Locale.ROOT, "cells in free regions: %d waves, %d helper runs, helper cap %d, open now %d", WAVES.sumThenReset(), HELPED.sumThenReset(), cap, open);
    }
}
