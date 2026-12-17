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
        Thread t = Thread.currentThread();
        d.repThreads |= t instanceof RegionThread r ? 1L << (r.number & 63) : 1L;
        if (d.repLogN + STRIDE > d.repLog.length) d.repLog = Arrays.copyOf(d.repLog, d.repLog.length * 2);
        d.repLog[d.repLogN++] = System.nanoTime();
        d.repLog[d.repLogN++] = nanos;
        if (CPU) {
            d.repLog[d.repLogN++] = cpuNanos;
            if (cpuNanos >= 0) {
                d.repCpu += cpuNanos;
                d.repCpuWall += nanos;
            }
        }
    }

    /** Server thread, in the window (all regions parked or between ticks). */
    static void window(MinecraftServer server) {
        if (!ON) return;
        long now = System.nanoTime();
        if (last == 0) {
            last = now;
            return;
        }
        if (now - last < EVERY) return;
        double secs = (now - last) / 1e9;
        last = now;
        int regions = 0;
        double cores = 0;
        List<Object[]> dump = new ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            FreeLevel fl = FreeLevel.of(level);
            if (fl == null) continue;
            for (Region r : fl.land.regions()) {
                if (!(r.game instanceof RegionData d)) continue;
                regions++;
                double used = d.repNanos / 1e9 / secs;
                cores += used;
                LOG.info(String.format(Locale.ROOT, "[ruby report] %s region %d: %d sections, %d chunks, %d entities, %.1f ticks/s, threads used %.2f (busy %.0f ms/s), on %d threads",
                    level.dimension().identifier(), r.id, r.sections().size(), d.lastChunks, d.ents.size(), d.repTicks / secs, used, d.repNanos / 1e6 / secs,
                    Long.bitCount(d.repThreads)));
                if (CPU_OK && d.repCpuWall > 0)
                    LOG.info(String.format(Locale.ROOT, "[ruby report] %s region %d: thread CPU %.0f ms/s, CPU/wall %.2f (summed over the window; per tick quantised on Windows)",
                        level.dimension().identifier(), r.id, d.repCpu / 1e6 / secs, d.repCpu / (double) d.repCpuWall));
                rustcore.region.FreeCells.Tally c = d.cellTally;
                if (c != null) {
                    // Cores: busy time of the region thread without its wait at the barriers, plus the time of all cells on all threads.
                    double coresUsed = (d.repNanos - c.wavesNanos + c.sumNanos) / 1e9 / secs;
                    LOG.info(String.format(Locale.ROOT, "[ruby report] %s region %d: cores used %.2f, %s", level.dimension().identifier(), r.id, coresUsed, c.text()));
                    c.reset();
                }
                dump.add(new Object[] {level.dimension().identifier().toString(), r.id, Arrays.copyOf(d.repLog, d.repLogN)});
                d.repLogN = 0;
                d.repTicks = 0;
                d.repNanos = 0;
                d.repThreads = 0;
                d.repCpu = 0;
                d.repCpuWall = 0;
            }
        }
        WRITER.execute(() -> write(dump));
        Global g = Global.current();
        LOG.info(String.format(Locale.ROOT, "[ruby report] %d regions over %.0f s, together %.2f threads used, pool %d threads", regions, secs, cores,
            g == null ? 0 : g.poolSize()));
        if (rustcore.region.FreeCells.ON) LOG.info("[ruby report] " + rustcore.region.FreeCells.text());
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
