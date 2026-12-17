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
import net.minecraft.Util;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

/**
 * ISOLATE: opt-in crash isolation of single regions, -Druby.isolate=on (off by default), free mode only.
 *
 * <p>Without it, a throw out of a region tick reaches RegionThread.run, which hands it to Global.fail; the Server thread throws it as a
 * ReportedException at the head of its next global tick, and the original runServer writes the crash report and stops the server, as
 * a throw out of the original level tick does. That path is unchanged when this is off ({@link #ON} is a static final false: the
 * region thread runs the same tick method as before, with the same frames and the same catch).
 *
 * <p>With it on, a throw that may be isolated ({@link #mayIsolate}) freezes only that region, before its tick ends (so the window that
 * may open right after sees it): it never ticks again and never merges. In the next window the Server thread writes a crash report for
 * it to crash-reports/ (like the original's, with the system report and a section on the region), disconnects the players standing in
 * frozen regions (not moved to spawn: spawn may itself be frozen or not loaded, and a teleport out of a region whose tick broke would run
 * the broken region's entity code on the way), saves the level as an autosave does (the original's crash path saves all chunks too, in
 * stopServer), and starts a fresh pool thread in place of the one that threw (so no thread state of mods, Forge snapshots or the wire
 * flag is left half set). Later windows disconnect any player found in a frozen region (one who logs in or walks or is teleported in).
 * The frozen land stays as it was until its chunks unload (saved then, as every unload is); loaded again it is a fresh region from the
 * saved state, as after a restart. Forced chunks (spawn chunks, /forceload) stay frozen until the server restarts.
 *
 * <p>Never isolated, the normal crash happens instead: errors of the VM or of class loading (OutOfMemoryError, StackOverflowError,
 * InternalError, LinkageError, ThreadDeath) anywhere in the cause chain; a throw that came back from work of another thread
 * (CompletionException, for example a chunk loaded by the Server thread for this region); a throw from a unit that took more than its
 * own region at any point (an entered region, VOID, the STOP, also the STOP taken for one server task and given back before the throw,
 * a lane) or the LEAF lock; a throw that did not come out of a unit body (between units, or out of beginUnit, endUnit or the LEAF
 * release at a unit's end); an IllegalStateException thrown by rustcore's own code (a broken invariant of the gate or the land); VOID; a folded level; a server that is stopping or
 * failing already; more than -Druby.isolate.max (default 4) isolated regions since the start. Throws on the Server thread (window,
 * steps, chunk part) always take the normal path.
 */
public final class Isolate {
    private static final Logger LOG = LogUtils.getLogger();
    /** Read once: off unless -Druby.isolate=on, and only with region threads in free mode. */
    public static final boolean ON = Global.THREADS && "on".equals(System.getProperty(rustcore.RubyProperties.key("ruby.isolate"), "off").trim().toLowerCase(Locale.ROOT));
    /** More isolated regions than this since the start: the next one crashes the server as before. */
    static final int MAX = Math.max(1, Integer.getInteger(rustcore.RubyProperties.key("ruby.isolate.max"), 4));

    private record Failed(RegionData d, Throwable t, RegionThread thread, String phase, Object at) {}

    private static final AtomicInteger isolated = new AtomicInteger();
    private static final ConcurrentLinkedQueue<Failed> pending = new ConcurrentLinkedQueue<>();
    /** Server thread only: the crash report file of each frozen region, for the disconnect message of later windows (re-login). */
    private static final java.util.Map<Region, String> files = new java.util.IdentityHashMap<>();

    private Isolate() {}

    /** Server thread, when free mode starts. */
    static void announce() {
        if (ON) LOG.warn("[free] -Druby.isolate=on: a region whose tick throws is frozen alone (at most {}, -Druby.isolate.max); its players are disconnected, the other regions run on", MAX);
    }

    /**
     * On the region thread, in the catch of RegionThread.tickIsolated: the tick of d threw t and has left all its units (it holds
     * nothing), but has not ended yet. True if only this region may stop; the caller then freezes it before the tick ends.
     * Only a throw out of the body of a unit that never took more than its own region (wideUnit, set when taken) qualifies.
     */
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

    /** An IllegalStateException thrown by rustcore itself (gate, land, threads): a broken invariant, never isolated. The self-test throw is not. */
    private static boolean internal(Throwable c) {
        if (!(c instanceof IllegalStateException)) return false;
        StackTraceElement[] st = c.getStackTrace();
        if (st.length == 0) return true;
        String cls = st[0].getClassName();
        return cls.startsWith("rustcore.") && !cls.equals(SelfTest.class.getName());
    }

    /** On the region thread, in RegionThread.tickIsolated, after d was frozen and before its tick ends: the next window does the rest. */
    static void failed(RegionData d, Throwable t, RegionThread thread) {
        String phase = RegionWatchdog.ON ? RegionWatchdog.phaseOf(d) : null;
        Object at = RegionWatchdog.ON ? RegionWatchdog.atOf(d) : null;
        LOG.error("[free] isolate: the tick of {} threw on {}; that region is frozen, the other regions run on. Crash report, disconnects and save follow in the next window", d + " of " + d.fl.level.dimension().location(), thread.getName(), t);
        pending.add(new Failed(d, t, thread, phase, at));
        LockSupport.unpark(thread.scheduler.global.thread);
    }

    /** Server thread, at the head of each window (all regions held): what came in, then players in frozen regions. */
    static void window(Global g) {
        // A server that fails already crashes at the head of its next tick (Global.throwIfFailed); nothing to isolate then.
        if (isolated.get() == 0 || g.failed()) return;
        for (Failed f; (f = pending.poll()) != null; ) handle(g, f);
        disconnectFrozen(g.server);
    }

    /**
     * A region froze since the last window. Its crash report, disconnects and the level save need a full park (the save writes
     * every chunk of the level, which with regions stopped mid-tick would save them half way through a tick), so the window waits for every
     * tick end (Global).
     */
    static boolean hasPending() {
        return ON && !pending.isEmpty();
    }

    /**
     * Server thread, in a window held by the STOP: only the players in frozen regions are disconnected (no save); a freeze that
     * came in after the window chose its path waits for the next window, which is a full park.
     */
    static void windowStopped(Global g) {
        if (isolated.get() == 0 || g.failed()) return;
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
            String level = d.fl.level.dimension().location().toString().replaceAll("[^A-Za-z0-9_.-]", "_");
            File out = new File(new File(server.getServerDirectory(), "crash-reports"), "crash-" + Util.getFilenameFormattedDateTime() + "-server-" + level + "-region-" + d.region.id + ".txt");
            if (report.saveToFile(out)) {
                file = out.getName();
                LOG.error("[free] isolate: the crash report of {} has been saved to: {}", d, out.getAbsolutePath());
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
        level.save(null, false, level.noSave);
        LOG.warn("[free] isolate: {} saved after {} froze", level.dimension().location(), d);
        g.scheduler.replace(f.thread);
    }

    /**
     * Server thread, in the window: every player standing in, or listed by, a frozen region is disconnected, with the crash report file of
     * that region if one was saved for it.
     */
    private static void disconnectFrozen(MinecraftServer server) {
        for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
            FreeLevel fl = FreeLevel.of(p.level());
            if (fl == null) continue;
            RegionData at = fl.zoneOf(p), listed = ((FreeEntity) p).rustcore$zone();
            RegionData frozen = at.region.frozen() ? at : listed != null && listed.region.frozen() ? listed : null;
            if (frozen == null || p.connection == null) continue;
            String where = frozen.region + " of " + fl.level.dimension().location();
            String file = files.get(frozen.region);
            LOG.warn("[free] isolate: disconnecting {} from frozen {}", p.getGameProfile().getName(), where);
            p.connection.disconnect(Component.literal("This area (" + where + ") stopped after an error and is frozen until its chunks unload or the server restarts. "
                + "The rest of the server keeps running." + (file == null ? "" : " Crash report: " + file)));
        }
    }
}
