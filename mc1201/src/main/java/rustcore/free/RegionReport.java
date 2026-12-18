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

/** Collects region and window timing when reporting is enabled; snapshots data in the window
 * and appends CSV rows on a background writer thread. */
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
    static final boolean CPU = ON && !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.tickCpu"), "on").trim());
    private static final java.lang.management.ThreadMXBean BEAN = CPU ? java.lang.management.ManagementFactory.getThreadMXBean() : null;
    private static final boolean CPU_OK = CPU && BEAN.isCurrentThreadCpuTimeSupported();
    private static final int STRIDE = CPU ? 3 : 2;
    static final int HIST = 256;
    static final int WAITS = Gate.Kind.values().length + 5;
    static final int ITEM_BLOCK_TICK = 0, ITEM_FLUID_TICK = 1, ITEM_CHUNK = 2, ITEM_BLOCK_EVENT = 3, ITEM_ENTITY = 4, ITEM_BLOCK_ENTITY = 5, ITEMS = 6;
    private static final String[] ITEM_NAMES = {"blockTick", "fluidTick", "chunk", "blockEvent", "entity", "blockEntity"};
    private static final String[] OWN_CAUSES = {"stop", "step", "enter", "held", "other"};
    static final int ITEM_HIST = 112;
    static final int SLOW_MAX = 8192;
    private static final long MS = 1_000_000L;

    private RegionReport() {}

    static long cpuNow() {
        return CPU_OK ? BEAN.getCurrentThreadCpuTime() : -1;
    }

    /** Records a completed region tick; called on the region's ticking thread before Gate.endTick. */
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

    /** Records window park timing before Gate.endTick so endTick's lock publishes writes before the Server thread reads them.
     * Reads parkWanted before parkAskAt because the Server thread writes parkAskAt before setting parkWanted. */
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

    /** Records timing for one tick item on the ticking thread and tracks slow items for GC correlation. */
    static void item(RegionData d, int kind, long nanos, Object what) {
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
            // Avoid mod toString() on entities and block entities since it may read outside this region.
            if (what instanceof net.minecraft.world.entity.Entity e)
                w = net.minecraft.world.entity.EntityType.getKey(e.getType()) + " at " + e.blockPosition().toShortString();
            else if (what instanceof net.minecraft.world.level.block.entity.TickingBlockEntity t) w = t.getType() + " at " + t.getPos().toShortString();
            else if (what instanceof net.minecraft.world.level.block.Block b) w = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b));
            else if (what instanceof net.minecraft.world.level.material.Fluid f) w = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(f));
            else w = String.valueOf(what);
        } catch (Throwable t) {
            w = what == null ? "null" : what.getClass().getName();
        }
        d.repItemWhat[kind] = w.length() > 120 ? w.substring(0, 120) + "..." : w;
    }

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

    /** Maps item duration to a log-linear histogram bucket (1 us below 4 us, 4 buckets per octave above). */
    static int itemBucket(long nanos) {
        long us = nanos / 1000L;
        if (us < 4) return (int) Math.max(0, us);
        int e = 63 - Long.numberOfLeadingZeros(us);
        int b = 4 * (e - 1) + (int) ((us >>> (e - 2)) & 3);
        return Math.min(ITEM_HIST - 1, b);
    }

    static double bucketTopMs(int b) {
        if (b < 4) return (b + 1) / 1000.0;
        int e = b / 4 + 1, sub = b % 4;
        return ((long) (5 + sub) << (e - 2)) / 1000.0;
    }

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

    static void yielded(RegionData d, int why, long nanos) {
        d.repYields++;
        if ((why & Gate.WANT_STOP) != 0) d.repYieldStop++;
        if ((why & Gate.WANT_ENTER) != 0) d.repYieldEnter++;
        if ((why & Gate.WANT_STEP) != 0) d.repYieldStep++;
        d.repYieldNs += nanos;
        if (nanos > d.repYieldMax) d.repYieldMax = nanos;
    }

    private static int percentile(int[] hist, int total, double p) {
        if (total == 0) return 0;
        long want = (long) Math.ceil(total * p), seen = 0;
        for (int i = 0; i < hist.length; i++) {
            seen += hist[i];
            if (seen >= want) return i;
        }
        return hist.length - 1;
    }

    private static String stage0Line(String level, Region r, RegionData d, double secs, Scheduler sched) {
        int p95 = percentile(d.repHist, d.repTicks, 0.95);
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
        b.append(String.format(Locale.ROOT, "; item yields %d (stop %d, enter %d, step %d), given back %.1f ms (max %.2f ms)%s", d.repYields, d.repYieldStop,
            d.repYieldEnter, d.repYieldStep, d.repYieldNs / 1e6, d.repYieldMax / 1e6, RegionThread.YIELD ? "" : " (-Druby.free.yield=off)"));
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

    /** Periodic report entry point; called on the Server thread during a window. */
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
        MovePushback.report(LOG);
        int regions = 0;
        double cores = 0;
        List<Object[]> dump = new ArrayList<>();
        Global g0 = Global.current();
        Scheduler sched = g0 == null ? null : g0.scheduler;
        if (g0 != null && Global.THREADS && !Lockstep.on()) LOG.info(g0.stage2Report());
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl == null) continue;
            for (Region r : fl.land.regions()) {
                if (!(r.game instanceof RegionData d)) continue;
                // Synchronize with post-tick bookkeeping on the region thread.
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
        LOG.info(GcWatch.report(secs));
        if (g != null) LOG.info(String.format(Locale.ROOT, "[ruby report] item yields in the gate so far: %d (-Druby.free.yield=%s)", g.gate.yields, RegionThread.YIELD ? "on" : "off"));
        if (rustcore.region.FreeCells.ON) LOG.info("[ruby report] " + rustcore.region.FreeCells.text());
        if (!Lockstep.on()) for (String line : WindowTimes.report().split("\n")) LOG.info(line);
        if (g != null) {
            String f = g.foreignSitesReport();
            if (f != null) for (String line : f.split("\n")) LOG.info(line);
        }
        if (Contain.on()) LOG.info("[ruby report] entity adds of region threads handed to the Server thread so far (start-up check 4 failed): {} adds, {} untracks", Contain.handed(), Contain.handedUntrack());
    }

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
