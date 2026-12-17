package rustcore.free;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * -Druby.report=on: every 30 s one line per region of every level: ticks per second, how much of a core it used on average
 * (busy time / wall time) and on how many different pool threads it ran. Every tick of every region is also appended to
 * rustcore-region-ticks.csv in the server folder (level,region,end in System.nanoTime ms,tick us,thread CPU ns of the tick), written by one
 * background thread so the window only copies arrays; the ticks after the last report (under 30 s) are not written. Without the property
 * nothing is counted or written. The CPU column is the ThreadMXBean CPU time of the thread over the same span as the tick us (-1 if the JVM
 * does not measure it); -Druby.free.tickCpu=off leaves it out (the old four columns).
 *
 * <p>On Windows HotSpot reads the thread CPU time with GetThreadTimes, which only moves on the scheduler clock tick (about 15.6 ms):
 * the per-tick CPU column of a 1-5 ms region tick is then 0 or a multiple of about 15.6 ms and must not be compared with its tick us
 * row by row. Only sums over many ticks are about right; the 30 s report line prints that sum per region (cpu ms/s and cpu/wall).
 * The first write of a JVM logs the column count and the file size before it, so rows of older runs (four columns) can be told apart.
 *
 * <p>Also, only with the report on: a second line per region (tick mean, p95 and max, TPS,
 * why it was behind, dropped ticks, gate waits inside its ticks by kind and OWN cause, the longest single item per kind with what it
 * was), the window lines of {@link WindowTimes} (window parts, the park, the slowest and last region to park, the window STOP shadow count)
 * and the Server thread's foreign writes by call site (Global.foreignSitesReport). Their per-item timing is a nanoTime pair per entity,
 * block entity, scheduled tick, chunk and block event, so it costs a little while on; off, the RegionReport.ON tests fold away.
 */
final class RegionReport {
    private static final Logger LOG = LoggerFactory.getLogger("ruby");
    static final boolean ON = "on".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.report"), "off").trim());
    private static final long EVERY = 30_000_000_000L;
    private static long last;
    private static final ExecutorService WRITER = ON ? Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ruby report writer");
        t.setDaemon(true);
        return t;
    }) : null;
    private static final Path FILE = Path.of("rustcore-region-ticks.csv");
    /** The CPU column is measured (only with the report on). */
    static final boolean CPU = ON && !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.tickCpu"), "on").trim());
    private static final java.lang.management.ThreadMXBean BEAN = CPU ? java.lang.management.ManagementFactory.getThreadMXBean() : null;
    private static final boolean CPU_OK = CPU && BEAN.isCurrentThreadCpuTimeSupported();
    /** Entries per tick in RegionData.repLog: end, wall ns, and with CPU the CPU ns. */
    private static final int STRIDE = CPU ? 3 : 2;
    /** Slots of the per-region tick histogram (whole ms; the last slot holds every longer tick). */
    static final int HIST = 256;
    /** Per-region gate wait sums: one per Gate.Kind, then the five OWN causes of Ctx.ownWhyNs. */
    static final int WAITS = Gate.Kind.values().length + 5;
    /** The item kinds of a region tick whose longest single item is reported. */
    static final int ITEM_BLOCK_TICK = 0, ITEM_FLUID_TICK = 1, ITEM_CHUNK = 2, ITEM_BLOCK_EVENT = 3, ITEM_ENTITY = 4, ITEM_BLOCK_ENTITY = 5, ITEMS = 6;
    private static final String[] ITEM_NAMES = {"blockTick", "fluidTick", "chunk", "blockEvent", "entity", "blockEntity"};
    private static final String[] OWN_CAUSES = {"stop", "step", "enter", "held", "other"};
    /** Slots of the per-kind item histogram (four per power of two of microseconds, see {@link #itemBucket}). */
    static final int ITEM_HIST = 112;
    /** Items over 5 ms kept per region and period for the GC check (the rest only counted). */
    static final int SLOW_MAX = 8192;
    private static final long MS = 1_000_000L;

    private RegionReport() {}

    /** End of a region tick, on the thread that ran it (one thread per region at a time). */
    /** Thread CPU time of the current thread now, ns; -1 if not measured. */
    static long cpuNow() {
        return CPU_OK ? BEAN.getCurrentThreadCpuTime() : -1;
    }

    static void ticked(RegionData d, long nanos, long cpuNanos) {
        if (!ON) return;
        d.repTicks++;
        d.repNanos += nanos;
        d.repHist[(int) Math.min(HIST - 1, nanos / 1_000_000L)]++;
        if (nanos > d.repMaxTick) d.repMaxTick = nanos;
        Thread t = Thread.currentThread();
        d.repThreads |= t instanceof RegionThread r ? 1L << (r.number & 63) : 1L;
        long now = System.nanoTime();
        park(d, now - nanos, now);
        if (d.repLogN + STRIDE > d.repLog.length) d.repLog = Arrays.copyOf(d.repLog, d.repLog.length * 2);
        d.repLog[d.repLogN++] = now;
        d.repLog[d.repLogN++] = nanos;
        if (CPU) {
            d.repLog[d.repLogN++] = cpuNanos;
            if (cpuNanos >= 0) {
                d.repCpu += cpuNanos;
                d.repCpuWall += nanos;
            }
        }
    }

    /**
     * Shadow audit, at the end of the region tick and still inside it (before Gate.endTick): if the Server thread is waiting for
     * the window's park, note whether this tick parks for it (when it ended) and whether it was already running at the ask and still
     * running at the grace (ask + {@link Scheduler#SHADOW_GRACE}), the point where window STOP would stop it mid-tick. Written here and not
     * after the tick (Scheduler.done): the Server thread can take all regions as soon as the last one's endTick lets go, and then reads
     * these fields at once (WindowTimes.park); endTick's lock orders these writes before its take. parkWanted is read first: the Server
     * thread writes parkAskAt before it sets any parkWanted, so a region asked to park sees the ask of this window.
     */
    private static void park(RegionData d, long start, long end) {
        boolean parks = d.region.parkWanted;
        Global g = Global.current();
        long ask = g == null ? 0 : g.parkAskAt;
        if (ask == 0) return;
        if (start - ask < 0 && end - (ask + Scheduler.SHADOW_GRACE) > 0) d.repShadowAsk = ask;
        if (parks && end - ask >= 0) {
            d.repParkedAt = end;
            d.repParkAsk = ask;
        }
    }

    /**
     * One item of a region tick (an entity, a block entity, a scheduled tick, a chunk, a block event) took this long; the
     * longest per kind is kept with what it was. The name is made only for a new longest. Ticking thread; report on only.
     */
    static void item(RegionData d, int kind, long nanos, Object what) {
        // Stop-the-world GC pauses can land on whatever item is running, so besides the longest one, track
        // counts over 1, 5 and 20 ms and the p99 per kind, and keep every item over 5 ms with its time span to check against
        // GC pauses when the report is written.
        d.repItemN[kind]++;
        d.repItemHist[kind * ITEM_HIST + itemBucket(nanos)]++;
        long end = 0;
        if (nanos > MS) {
            d.repItemOver[kind * 3]++;
            if (nanos > 5 * MS) {
                d.repItemOver[kind * 3 + 1]++;
                if (nanos > 20 * MS) d.repItemOver[kind * 3 + 2]++;
                end = System.nanoTime();
                slow(d, kind, end - nanos, end);
            }
        }
        if (nanos <= d.repItemMax[kind]) return;
        d.repItemMax[kind] = nanos;
        if (end == 0) end = System.nanoTime();
        d.repItemMaxAt[2 * kind] = end - nanos;
        d.repItemMaxAt[2 * kind + 1] = end;
        String w;
        try {
            // No mod toString() for entities and block entities (it may read the world beside this region): type and position only.
            if (what instanceof net.minecraft.world.entity.Entity e)
                w = net.minecraft.world.entity.EntityType.getKey(e.getType()) + " at " + e.blockPosition().toShortString();
            else if (what instanceof net.minecraft.world.level.block.entity.TickingBlockEntity t) w = t.getType() + " at " + t.getPos().toShortString();
            else if (what instanceof net.minecraft.world.level.block.Block b) w = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b));
            else if (what instanceof net.minecraft.world.level.material.Fluid f) w = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(f));
            else w = String.valueOf(what); // ChunkPos, BlockEventData: plain records
        } catch (Throwable t) {
            w = what == null ? "null" : what.getClass().getName();
        }
        d.repItemWhat[kind] = w.length() > 120 ? w.substring(0, 120) + "..." : w;
    }

    /** An item over 5 ms, kept for the GC check at report time. */
    private static void slow(RegionData d, int kind, long start, long end) {
        int n = d.repSlowN;
        if (n >= SLOW_MAX) {
            d.repSlowLost++;
            return;
        }
        if (2 * n + 2 > d.repSlow.length) d.repSlow = Arrays.copyOf(d.repSlow, d.repSlow.length * 2);
        if (n + 1 > d.repSlowKind.length) d.repSlowKind = Arrays.copyOf(d.repSlowKind, d.repSlowKind.length * 2);
        d.repSlow[2 * n] = start;
        d.repSlow[2 * n + 1] = end;
        d.repSlowKind[n] = (byte) kind;
        d.repSlowN = n + 1;
    }

    /**
     * The histogram slot of an item time. Below 4 us one slot per us; above, four slots per power of two (each a quarter of
     * the octave), so the p99 read back is at most 25% high; the last slot holds everything longer (about 470 s and more).
     */
    static int itemBucket(long nanos) {
        long us = nanos / 1000L;
        if (us < 4) return (int) Math.max(0, us);
        int e = 63 - Long.numberOfLeadingZeros(us);
        int b = 4 * (e - 1) + (int) ((us >>> (e - 2)) & 3);
        return Math.min(ITEM_HIST - 1, b);
    }

    /** The upper end of a slot of {@link #itemBucket}, in ms. */
    static double bucketTopMs(int b) {
        if (b < 4) return (b + 1) / 1000.0;
        int e = b / 4 + 1, sub = b % 4;
        return ((long) (5 + sub) << (e - 2)) / 1000.0;
    }

    /** The slot of the p-th fraction of n items in the histogram of one kind. */
    private static int itemPercentile(int[] hist, int kind, int n, double p) {
        if (n == 0) return 0;
        long want = (long) Math.ceil(n * p), seen = 0;
        int base = kind * ITEM_HIST;
        for (int i = 0; i < ITEM_HIST; i++) {
            seen += hist[base + i];
            if (seen >= want) return i;
        }
        return ITEM_HIST - 1;
    }

    /** An item yield of RegionThread.yieldItem (why: Region.wanted when it was read, a hint), and how long the unit was given back. */
    static void yielded(RegionData d, int why, long nanos) {
        d.repYields++;
        if ((why & Gate.WANT_STOP) != 0) d.repYieldStop++;
        if ((why & Gate.WANT_ENTER) != 0) d.repYieldEnter++;
        if ((why & Gate.WANT_STEP) != 0) d.repYieldStep++;
        d.repYieldNs += nanos;
        if (nanos > d.repYieldMax) d.repYieldMax = nanos;
    }

    /** The p-th percentile (0..1) of a histogram in whole ms; the last slot reads as "HIST - 1 or more". */
    private static int percentile(int[] hist, int total, double p) {
        if (total == 0) return 0;
        long want = (long) Math.ceil(total * p), seen = 0;
        for (int i = 0; i < hist.length; i++) {
            seen += hist[i];
            if (seen >= want) return i;
        }
        return hist.length - 1;
    }

    /** The second per-region line (tick spread, behind causes, gate waits by cause, longest items); resets its sums. */
    private static String stage0Line(String level, Region r, RegionData d, double secs, Scheduler sched) {
        int p95 = percentile(d.repHist, d.repTicks, 0.95);
        // The histogram slot i holds ticks of i to i + 1 ms: print the slot's upper bound ("<= 51 ms" for a 50.9 ms p95).
        StringBuilder b = new StringBuilder(String.format(Locale.ROOT, "[ruby report] %s region %d: tick mean %.2f ms, p95 %s ms, max %.1f ms, %.1f TPS",
            level, r.id, d.repTicks == 0 ? 0 : d.repNanos / 1e6 / d.repTicks, d.repTicks == 0 ? "0" : p95 >= HIST - 1 ? ">=" + (HIST - 1) : "<=" + (p95 + 1),
            d.repMaxTick / 1e6, d.repTicks / secs));
        if (sched != null) {
            long[] st = sched.takeStats(d);
            b.append(String.format(Locale.ROOT, "; behind: long tick %d, late start %d, excused by gate waits %d (behindExcuse %s); dropped %d",
                st[3], st[4], st[5], Scheduler.BEHIND_EXCUSE ? "on" : "off", st[1]));
        }
        long all = 0;
        int kinds = Gate.Kind.values().length;
        for (int i = 0; i < kinds; i++) all += d.repWait[i];
        b.append(String.format(Locale.ROOT, "; gate waits in ticks %.0f ms (%.2f ms/tick)", all / 1e6, d.repTicks == 0 ? 0 : all / 1e6 / d.repTicks));
        if (all > 0) {
            b.append(':');
            for (Gate.Kind k : Gate.Kind.values()) {
                long w = d.repWait[k.ordinal()];
                if (w <= 0) continue;
                b.append(String.format(Locale.ROOT, " %s %.1f", k, w / 1e6));
                if (k == Gate.Kind.OWN) {
                    b.append(" [");
                    for (int c = 0; c < OWN_CAUSES.length; c++)
                        b.append(c == 0 ? "" : " ").append(OWN_CAUSES[c]).append(' ').append(String.format(Locale.ROOT, "%.1f", d.repWait[kinds + c] / 1e6));
                    b.append(']');
                }
            }
        }
        // Item yields (RegionThread.yieldItem) and the time the unit was given back for them (what they served).
        b.append(String.format(Locale.ROOT, "; item yields %d (stop %d, enter %d, step %d), given back %.1f ms (max %.2f ms)%s", d.repYields, d.repYieldStop,
            d.repYieldEnter, d.repYieldStep, d.repYieldNs / 1e6, d.repYieldMax / 1e6, RegionThread.YIELD ? "" : " (-Druby.free.yield=off)"));
        // Per kind the count, the counts over 1/5/20 ms (the >5 ms ones with how many overlapped a GC pause), the p99 and
        // the longest one (marked when a GC pause fell into it: then it says more about the GC than about the item).
        int[] inGc = new int[ITEMS];
        for (int i = 0; i < d.repSlowN; i++) if (GcWatch.overlaps(d.repSlow[2 * i], d.repSlow[2 * i + 1])) inGc[d.repSlowKind[i]]++;
        b.append("; items:");
        boolean any = false;
        for (int i = 0; i < ITEMS; i++) {
            int n = d.repItemN[i];
            if (n == 0) continue;
            any = true;
            boolean maxInGc = GcWatch.overlaps(d.repItemMaxAt[2 * i], d.repItemMaxAt[2 * i + 1]);
            b.append(String.format(Locale.ROOT, " %s %d, >1ms %d, >5ms %d (%d in GC), >20ms %d, p99 <=%.2f ms, longest %.2f ms (%s)%s;", ITEM_NAMES[i], n,
                d.repItemOver[3 * i], d.repItemOver[3 * i + 1], inGc[i], d.repItemOver[3 * i + 2], bucketTopMs(itemPercentile(d.repItemHist, i, n, 0.99)),
                d.repItemMax[i] / 1e6, d.repItemWhat[i], maxInGc ? " during a GC pause" : ""));
        }
        if (!any) b.append(" none");
        if (d.repSlowLost > 0) b.append(String.format(Locale.ROOT, " (%d items over 5 ms not checked for GC)", d.repSlowLost));
        Arrays.fill(d.repHist, 0);
        Arrays.fill(d.repWait, 0);
        Arrays.fill(d.repItemMax, 0);
        Arrays.fill(d.repItemMaxAt, 0);
        Arrays.fill(d.repItemWhat, null);
        Arrays.fill(d.repItemN, 0);
        Arrays.fill(d.repItemOver, 0);
        Arrays.fill(d.repItemHist, 0);
        d.repSlowN = d.repSlowLost = 0;
        d.repYields = d.repYieldStop = d.repYieldEnter = d.repYieldStep = 0;
        d.repYieldNs = d.repYieldMax = 0;
        d.repMaxTick = 0;
        return b.toString();
    }

    /** Server thread, in the window (all regions parked or between ticks). */
    static void window(MinecraftServer server) {
        if (!ON) return;
        long now = System.nanoTime();
        if (last == 0) {
            last = now;
            GcWatch.start();
            return;
        }
        if (now - last < EVERY) return;
        double secs = (now - last) / 1e9;
        last = now;
        int regions = 0;
        double cores = 0;
        List<Object[]> dump = new ArrayList<>();
        Global g0 = Global.current();
        Scheduler sched = g0 == null ? null : g0.scheduler;
        // Window STOP report: windows by path, STOP latency, regions stopped mid-tick, owed parks, deferred land changes,
        // the budget and the global tick rate. Not in lockstep (always the full park).
        if (g0 != null && Global.THREADS && !Lockstep.on()) LOG.info(g0.stage2Report());
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl == null) continue;
            for (Region r : fl.land.regions()) {
                if (!(r.game instanceof RegionData d)) continue;
                // A region thread may still be in its post-tick bookkeeping (RegionTick.run, under the same lock).
                synchronized (d) {
                    regions++;
                    double used = d.repNanos / 1e9 / secs;
                    cores += used;
                    LOG.info(String.format(Locale.ROOT, "[ruby report] %s region %d: %d sections, %d chunks, %d entities, %.1f ticks/s, threads used %.2f (busy %.0f ms/s), on %d threads",
                        level.dimension().location(), r.id, r.sections().size(), d.lastChunks, d.ents.size(), d.repTicks / secs, used, d.repNanos / 1e6 / secs,
                        Long.bitCount(d.repThreads)));
                    LOG.info(stage0Line(level.dimension().location().toString(), r, d, secs, sched));
                    if (CPU_OK && d.repCpuWall > 0)
                        LOG.info(String.format(Locale.ROOT, "[ruby report] %s region %d: thread CPU %.0f ms/s, CPU/wall %.2f (summed over the window; per tick quantised on Windows)",
                            level.dimension().location(), r.id, d.repCpu / 1e6 / secs, d.repCpu / (double) d.repCpuWall));
                    rustcore.region.FreeCells.Tally c = d.cellTally;
                    if (c != null) {
                        // Cores: busy time of the region thread without its wait at the barriers, plus the time of all cells on all threads.
                        double coresUsed = (d.repNanos - c.wavesNanos + c.sumNanos) / 1e9 / secs;
                        LOG.info(String.format(Locale.ROOT, "[ruby report] %s region %d: cores used %.2f, %s", level.dimension().location(), r.id, coresUsed, c.text()));
                        c.reset();
                    }
                    dump.add(new Object[] {level.dimension().location().toString(), r.id, Arrays.copyOf(d.repLog, d.repLogN)});
                    d.repLogN = 0;
                    d.repTicks = 0;
                    d.repNanos = 0;
                    d.repThreads = 0;
                    d.repCpu = 0;
                    d.repCpuWall = 0;
                }
            }
        }
        WRITER.execute(() -> write(dump));
        Global g = Global.current();
        LOG.info(String.format(Locale.ROOT, "[ruby report] %d regions over %.0f s, together %.2f threads used, pool %d threads", regions, secs, cores,
            g == null ? 0 : g.poolSize()));
        // The JVM's GC pauses of the same period (the item lines above mark items a pause fell into).
        LOG.info(GcWatch.report(secs));
        if (g != null) LOG.info(String.format(Locale.ROOT, "[ruby report] item yields in the gate so far: %d (-Druby.free.yield=%s)", g.gate.yields, RegionThread.YIELD ? "on" : "off"));
        if (rustcore.region.FreeCells.ON) LOG.info("[ruby report] " + rustcore.region.FreeCells.text());
        // Where the window's time goes, the park and its shadow audit, and the Server thread's foreign writes by site.
        if (!Lockstep.on()) for (String line : WindowTimes.report().split("\n")) LOG.info(line);
        if (g != null) {
            String f = g.foreignSitesReport();
            if (f != null) for (String line : f.split("\n")) LOG.info(line);
        }
        if (Contain.on()) LOG.info("[ruby report] entity adds of region threads handed to the Server thread so far (start-up check 4 failed): {} adds, {} untracks", Contain.handed(), Contain.handedUntrack());
    }

    /** Writer thread only: the column count was logged for this JVM. */
    private static boolean told;

    private static void write(List<Object[]> dump) {
        if (!told) {
            told = true;
            long size;
            try {
                size = Files.exists(FILE) ? Files.size(FILE) : 0;
            } catch (IOException ex) {
                size = -1;
            }
            LOG.info("[ruby report] {}: this run appends rows of {} columns from byte {} on", FILE.toAbsolutePath(), CPU ? 5 : 4, size);
        }
        StringBuilder sb = new StringBuilder();
        for (Object[] e : dump) {
            long[] log = (long[]) e[2];
            for (int i = 0; i + STRIDE - 1 < log.length; i += STRIDE) {
                sb.append(e[0]).append(',').append(e[1]).append(',').append(log[i] / 1_000_000L).append(',').append(log[i + 1] / 1000L);
                if (CPU) sb.append(',').append(log[i + 2]);
                sb.append((char) 10);
            }
        }
        try (BufferedWriter w = Files.newBufferedWriter(FILE, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            w.write(sb.toString());
        } catch (IOException ex) {
            LOG.warn("[ruby report] cannot write {}: {}", FILE, ex.toString());
        }
    }
}
