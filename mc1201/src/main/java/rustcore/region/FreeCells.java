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

/** Runs entity cell waves inside a free region: players first, then parallel cell waves, then serial remainder.
 * Foreign accesses pause sibling cells first; helpers yield back to due region ticks between cells. */
public final class FreeCells {
    public static final boolean ON = Hooks.CELLS_IN_FREE;
    /** Entities closer than this to another free region run serially on the region thread. */
    public static final int BORDER = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.freeBorder"), 24);

    /** Free-region pool thread interface for running cells and yielding between waves. */
    public interface Worker {
        Region cell();

        void beginCell(Region cell, Object host);

        void endCell();

        boolean regionDue();

        /** Safe point on the host thread between waves to yield the region unit if wanted. */
        default void waveEnd() {}
    }

    /** Per-region cell statistics; written only by the region's own thread. */
    public static final class Tally {
        public long phases, fallbacks, waves, cells, inCells, serialEntities, players;
        public long phaseNanos, wavesNanos, sumNanos, longestNanos, helperNanos, serialNanos;
        public long threadsPerWave;
        public final Set<Thread> threads = new java.util.HashSet<>();
        public final long[] stops = new long[Why.ALL.length];
        public long waitedNanos;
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

    public static volatile Runnable wake = () -> {};
    private static final Object LOCK = new Object();
    private static final List<Wave> OPEN = new ArrayList<>();
    private static int helpers, cap = 1;
    private static final AtomicInteger NUMBERS = new AtomicInteger(1 << 30);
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

    public static void helpers(int max) {
        synchronized (LOCK) {
            cap = Math.max(0, max);
        }
    }

    /** True when an open wave can take a helper; called under the scheduler lock (LOCK nests inside it). */
    public static boolean wanted() {
        synchronized (LOCK) {
            return pick() != null;
        }
    }

    private static Wave pick() {
        // Keep helpers + open-wave hosts <= pool - 1 so at least one pool thread stays free for region ticks.
        if (helpers >= cap - Math.max(0, OPEN.size() - 1)) return null;
        Wave best = null;
        for (Wave w : OPEN) {
            if (!w.open() || w.helpers >= w.max) continue;
            if (best == null || w.ideal < best.ideal) best = w;
        }
        return best;
    }

    /** Runs cells from an open wave on an idle pool thread until empty or a region tick is due. */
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

    /** Ticks a region's entities in parallel cell waves on the region's pool thread.
     * Returns false (ticking nothing) if too small or wave 0 finds no cut, so the caller ticks serially. */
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
            alone = cap == 0;
        }
        if (alone || wave.size() < 2 * Cells.MIN) {
            tally.fallbacks++;
            return false;
        }
        // Check for a wave-0 cut before ticking players so fallbacks keep vanilla entity order.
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
        for (Entity p : players) tick.accept(p);
        tally.players += players.size();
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

    /** Guarded getRootVehicle; falls back to the entity itself if a mod override throws. */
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
        // Under Isolate, wrap helper-thread failures in CompletionException so they are not isolated
        // (the helper's thread-local state may be half-updated).
        if (error != null && rustcore.free.Isolate.ON && w.gate.failedOn() != Thread.currentThread())
            throw new java.util.concurrent.CompletionException("cell of a free region failed on a helper thread", error);
        if (error != null) FreeCells.<RuntimeException>rethrow(error);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void rethrow(Throwable error) throws T {
        throw (T) error;
    }

    /** Pauses sibling cells before a cell accesses the region's gate context or shared data. */
    public static void holdForFree(Why why) {
        Region r = Phase.region();
        if (r == null || r.thread == null || !r.cells()) return;
        // Own-region stops target r.id so the gate prefers them without marking other cells touched;
        // cross-region and loading stops use Gate.ANY.
        if (why == Why.LIST || why == Why.POI || why == Why.BLOCK) {
            if (!r.exclusive()) r.hold(why, r.id);
        } else {
            r.hold(why, Gate.ANY);
        }
    }

    public static String text() {
        int open;
        synchronized (LOCK) {
            open = OPEN.size();
        }
        return String.format(Locale.ROOT, "cells in free regions: %d waves, %d helper runs, helper cap %d, open now %d", WAVES.sumThenReset(), HELPED.sumThenReset(), cap, open);
    }
}
