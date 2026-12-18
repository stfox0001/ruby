package rustcore.free;

import com.mojang.logging.LogUtils;
import java.io.File;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.util.Util;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

/**
 * Opt-in crash isolation for individual regions (-Druby.isolate=on, free mode only).
 * Eligible region-tick throws freeze only that region; on the next full window the Server thread writes a crash report,
 * disconnects players in frozen regions, saves the level, and replaces the pool thread while other regions keep running.
 */
public final class Isolate {
    private static final Logger LOG = LogUtils.getLogger();
    /** Enabled only when -Druby.isolate=on and region threads are active. */
    public static final boolean ON = Global.THREADS && "on".equals(System.getProperty(rustcore.RubyProperties.key("ruby.isolate"), "off").trim().toLowerCase(Locale.ROOT));
    static final int MAX = Math.max(1, Integer.getInteger(rustcore.RubyProperties.key("ruby.isolate.max"), 4));

    private record Failed(RegionData d, Throwable t, RegionThread thread, String phase, Object at) {}

    private static final AtomicInteger isolated = new AtomicInteger();
    private static final ConcurrentLinkedQueue<Failed> pending = new ConcurrentLinkedQueue<>();
    private static final java.util.Map<Region, String> files = new java.util.IdentityHashMap<>();

    static boolean hasPending() { return !pending.isEmpty(); }

    private Isolate() {}

    static void announce() {
        if (ON) LOG.warn("[free] -Druby.isolate=on: a region whose tick throws is frozen alone (at most {}, -Druby.isolate.max); its players are disconnected, the other regions run on", MAX);
    }

    /** True if the throw may isolate d alone; rejects VM/linkage/internal invariant errors and units that held wider locks. */
    static boolean mayIsolate(Throwable t, RegionThread thread, RegionData d) {
        Global g = thread.scheduler.global;
        if (!g.looping || g.failed() || d.region.isVoid || d.region.retired() || d.fl.land.folded()) return false;
        if (thread.wideUnit || !thread.inBody || thread.endingUnit) return false;
        for (Throwable c = t, seen = null; c != null && c != seen; seen = c, c = c.getCause()) {
            if (c instanceof VirtualMachineError || c instanceof LinkageError || c instanceof ThreadDeath) return false;
            if (c instanceof java.util.concurrent.CompletionException || c instanceof java.util.concurrent.ExecutionException) return false;
            if (internal(c)) return false;
        }
        int n = isolated.incrementAndGet();
        if (n > MAX) {
            LOG.error("[free] isolate: {} regions isolated already (-Druby.isolate.max={}); this throw crashes the server as without isolation", n - 1, MAX);
            return false;
        }
        return true;
    }

    private static boolean internal(Throwable c) {
        if (!(c instanceof IllegalStateException)) return false;
        StackTraceElement[] st = c.getStackTrace();
        if (st.length == 0) return true;
        String cls = st[0].getClassName();
        return cls.startsWith("rustcore.") && !cls.equals(SelfTest.class.getName());
    }

    /** Queues a newly frozen region for Server-thread reporting, disconnect, and save in the next full window. */
    static void failed(RegionData d, Throwable t, RegionThread thread) {
        String phase = RegionWatchdog.ON ? RegionWatchdog.phaseOf(d) : null;
        Object at = RegionWatchdog.ON ? RegionWatchdog.atOf(d) : null;
        LOG.error("[free] isolate: the tick of {} threw on {}; that region is frozen, the other regions run on. Crash report, disconnects and save follow in the next window", d + " of " + d.fl.level.dimension().identifier(), thread.getName(), t);
        pending.add(new Failed(d, t, thread, phase, at));
        LockSupport.unpark(thread.scheduler.global.thread);
    }

    /** Server thread in a full window: processes pending isolated regions and disconnects players in frozen regions. */
    static void window(Global g) {
        if (isolated.get() == 0 || g.failed()) return;
        for (Failed f; (f = pending.poll()) != null; ) handle(g, f);
        disconnectFrozen(g.server);
    }

    private static void handle(Global g, Failed f) {
        RegionData d = f.d;
        MinecraftServer server = g.server;
        CrashReport report = f.t instanceof ReportedException r ? r.getReport() : CrashReport.forThrowable(f.t, "Ticking region (isolated)");
        CrashReportCategory c = report.addCategory("ruby isolated region");
        c.setDetail("Region", RegionWatchdog.region(d));
        c.setDetail("Thread", f.thread.getName());
        c.setDetail("Phase", f.phase == null ? "unknown (-Druby.free.stallMs=0)" : f.phase);
        c.setDetail("On", f.at == null ? "unknown" : RegionWatchdog.describe(f.at));
        c.setDetail("Isolated regions", isolated.get() + " of at most " + MAX);
        c.setDetail("Then", "the region is frozen until its chunks unload or the server restarts; its players are disconnected; the level is saved; the other regions run on");
        String file = null;
        try {
            server.fillSystemReport(report.getSystemReport());
            String level = d.fl.level.dimension().identifier().toString().replaceAll("[^A-Za-z0-9_.-]", "_");
            java.nio.file.Path out = server.getServerDirectory().resolve("crash-reports").resolve("crash-" + Util.getFilenameFormattedDateTime() + "-server-" + level + "-region-" + d.region.id + ".txt");
            if (report.saveToFile(out, net.minecraft.ReportType.CRASH)) {
                file = out.getFileName().toString();
                LOG.error("[free] isolate: the crash report of {} has been saved to: {}", d, out.toAbsolutePath());
            } else {
                LOG.error("[free] isolate: we were unable to save the crash report of {} to disk", d);
            }
        } catch (RuntimeException e) {
            LOG.error("[free] isolate: the crash report of {} could not be written", d, e);
        }
        if (file != null) files.put(d.region, file);
        disconnectFrozen(server);
        ServerLevel level = d.fl.level;
        // As the original autosave (saveAllChunks: level.save(null, false, noSave)); the window holds every region, so the saves of the
        // frozen region's chunks run at once.
        level.save(null, false, level.noSave || net.minecraft.SharedConstants.DEBUG_DONT_SAVE_WORLD);
        LOG.warn("[free] isolate: {} saved after {} froze", level.dimension().identifier(), d);
        g.scheduler.replace(f.thread);
    }

    private static void disconnectFrozen(MinecraftServer server) {
        for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
            FreeLevel fl = FreeLevel.of(p.level());
            if (fl == null) continue;
            RegionData at = fl.zoneOf(p), listed = ((FreeEntity) p).rustcore$zone();
            RegionData frozen = at.region.frozen() ? at : listed != null && listed.region.frozen() ? listed : null;
            if (frozen == null || p.connection == null) continue;
            String where = frozen.region + " of " + fl.level.dimension().identifier();
            String file = files.get(frozen.region);
            LOG.warn("[free] isolate: disconnecting {} from frozen {}", p.getGameProfile().name(), where);
            p.connection.disconnect(Component.literal("This area (" + where + ") stopped after an error and is frozen until its chunks unload or the server restarts. "
                + "The rest of the server keeps running." + (file == null ? "" : " Crash report: " + file)));
        }
    }
}
