package rustcore.free;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import rustcore.Platform;
import rustcore.RubyPaths;
import rustcore.RubyProperties;
import rustcore.detect.DetectEngine;
import rustcore.detect.ReportStore;
import rustcore.detect.StackClassifier;

/**
 * Runtime concurrency detector, on-the-spot mod-lane mitigation (non-lockstep mode only),
 * local privacy-sanitized report collection ({@code ruby-reports/}), startup reminder, and {@code /ruby report}.
 *
 * <p>Switches:
 * <ul>
 *   <li>{@code -Druby.detect=off}: disables all runtime detection, reporting, and auto-lane mitigation (default: on).</li>
 *   <li>{@code -Druby.detect.lane=off}: disables automatic Gate.Lane mitigation while keeping detection and reporting (default: on).</li>
 * </ul>
 */
public final class RuntimeDetect {
    private static final Logger LOG = LoggerFactory.getLogger("ruby");

    public static final boolean ON = !"off".equalsIgnoreCase(
            System.getProperty(RubyProperties.key("ruby.detect"), "on").trim());
    public static final boolean LANE_ON = ON && !"off".equalsIgnoreCase(
            System.getProperty(RubyProperties.key("ruby.detect.lane"), "on").trim());

    /** Fast-path guard: false until at least one dynamic lane has been installed. */
    private static volatile boolean hasLanes;
    private static volatile DetectEngine engine;
    private static volatile ReportStore.EnvironmentInfo cachedEnv;
    private static volatile MinecraftServer currentServer;
    private static final ThreadLocal<Throwable> LAST_HANDLED = new ThreadLocal<>();

    private RuntimeDetect() {}

    private static Path reportsDir() {
        return RubyPaths.detectReports(Platform.get().gameDir());
    }

    private static DetectEngine engine() {
        DetectEngine e = engine;
        if (e != null) return e;
        synchronized (RuntimeDetect.class) {
            e = engine;
            if (e != null) return e;
            StackClassifier.MixinResolver mixinResolver = new StackClassifier.MixinResolver() {
                @Override
                public String mixinClassOf(String targetClass, String methodName) {
                    return ModFrames.mixinOf(targetClass, methodName);
                }

                @Override
                public String modIdInMethodName(String methodName) {
                    return ModFrames.modIdIn(methodName);
                }
            };
            StackClassifier.ModResolver modResolver = (className, hintModId) -> {
                String jar = jarFilenameOf(className);
                String modId = hintModId;
                if (modId == null || modId.isEmpty()) {
                    modId = Platform.get().modIdOf(className, jar);
                }
                if (modId == null || modId.isEmpty()) {
                    modId = StackClassifier.guessModIdFromClass(className);
                }
                return new StackClassifier.ModInfo(modId, jar);
            };
            e = new DetectEngine(ON, LANE_ON, ModLanes.SHORT, reportsDir(), modResolver, mixinResolver);
            engine = e;
            return e;
        }
    }

    /** Extracts only the jar filename (never directory paths) for a class, or "unknown". */
    private static String jarFilenameOf(String className) {
        try {
            URL u = RuntimeDetect.class.getClassLoader().getResource(className.replace('.', '/') + ".class");
            if (u == null) return "unknown";
            String s = u.toString();
            int bang = s.indexOf("!/");
            if (bang < 0) return "unknown";
            s = s.substring(0, bang);
            int hash = s.indexOf('#');
            if (hash < 0) hash = s.indexOf("%23");
            if (hash >= 0) s = s.substring(0, hash);
            s = s.substring(s.lastIndexOf('/') + 1);
            return s.isEmpty() ? "unknown" : s;
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    /**
     * Hot-path hook before a work item (Block, Fluid, Entity, BlockEntity, TickingBlockEntity) runs in a region tick.
     * When no dynamic lane has been installed, costs only a single volatile boolean read.
     */
    public static void enterWork(Object work) {
        if (!ON || !hasLanes || work == null) return;
        String tickerType = work instanceof TickingBlockEntity tbe ? safeTickerType(tbe) : null;
        Gate.Lane lane = engine().laneFor(work, tickerType);
        if (lane == null) return;
        acquireLane(lane);
    }

    private static void acquireLane(Gate.Lane lane) {
        RegionThread t = Threads.regionThread();
        if (t == null) {
            Global g = Global.current();
            if (g != null && Thread.currentThread() == g.thread && !g.windowOpen) {
                g.gate.serverLane(lane, Threads.laneServe(g, lane));
            }
            return;
        }
        Ctx c = t.gateCtx();
        if (!c.inUnit) return;
        boolean cell = t.inCell();
        if (cell) t.borrow(c, rustcore.region.Why.FREE);
        try {
            if (c.held.contains(t.gate.stopRes()) || c.held.contains(lane)) return;
            if (Isolate.ON) t.markWide();
            t.gate.lane(c, lane);
        } finally {
            if (cell) t.giveBack(c);
        }
    }

    /**
     * Item-level catch inside {@link RegionTick}. Records concurrency exceptions and, in non-lockstep mode,
     * attaches a per-mod {@link Gate.Lane} so subsequent ticks serialize safely.
     *
     * @return true if the exception was absorbed after installing/activating a lane (tick continues to next item);
     *         false if the caller must rethrow.
     */
    public static boolean handleWorkException(Throwable thrown, RegionData d, String phase, Object work) {
        if (!ON || thrown == null) return false;
        RegionThread rt = Threads.regionThread();
        if (rt == null) return false;
        try {
            String tickerType = work instanceof TickingBlockEntity tbe ? safeTickerType(tbe) : null;
            boolean alreadyHeld = false;
            if (hasLanes && work != null) {
                Gate.Lane existing = engine().laneFor(work, tickerType);
                alreadyHeld = existing != null && rt.gateCtx().held.contains(existing);
            }
            DetectEngine.Outcome out = engine().onException(
                    thrown,
                    regionLabel(d, phase),
                    Lockstep.on(),
                    work != null ? work.getClass() : null,
                    tickerType,
                    alreadyHeld,
                    environment(),
                    collectSecrets()
            );
            if (!out.handled()) return false;
            if (out.laneAdded()) hasLanes = true;
            logOutcome(out, d, phase);
            if (out.absorbException()) {
                Threads.leafRelease(rt);
                return true;
            }
            LAST_HANDLED.set(thrown);
            return false;
        } catch (Throwable internal) {
            LOG.warn("[ruby] runtime detect failed while handling exception: {}", internal.toString());
            return false;
        }
    }

    /**
     * Outer region-tick catch in {@link RegionThread}. Catches any concurrency exception that escaped
     * outside item-level wrappers (e.g. chunks, tracker, or when auto-lane did not absorb).
     */
    public static void onRegionException(Throwable thrown, RegionData d) {
        if (!ON || thrown == null) return;
        if (LAST_HANDLED.get() == thrown) {
            LAST_HANDLED.remove();
            return;
        }
        try {
            DetectEngine.Outcome out = engine().onException(
                    thrown,
                    regionLabel(d, null),
                    Lockstep.on(),
                    null,
                    null,
                    false,
                    environment(),
                    collectSecrets()
            );
            if (!out.handled()) return;
            if (out.laneAdded()) hasLanes = true;
            logOutcome(out, d, null);
        } catch (Throwable internal) {
            LOG.warn("[ruby] runtime detect failed in region catch: {}", internal.toString());
        }
    }

    /** Existing AUDIT hook: entity ticked twice in one tick without a mount/dismount (FreeLevel.doubleTick). */
    public static void onDoubleTick(Entity entity, FreeLevel fl) {
        if (!ON) return;
        try {
            Throwable marker = new Throwable("Entity ticked twice in one tick");
            DetectEngine.Outcome out = engine().onAudit(
                    "AuditDoubleTick",
                    marker,
                    regionLabel(RegionData.current(), "entities"),
                    environment(),
                    collectSecrets()
            );
            if (out.handled() && out.firstTime()) {
                LOG.warn("[ruby] runtime detect: AUDIT double-tick attributed to mod {} ({}) at {}; report written to ruby-reports/{}",
                        out.finding().modId(), out.finding().jarName(), out.finding().location(),
                        out.reportFile() == null ? "" : out.reportFile().getFileName());
            }
        } catch (Throwable ignored) {
            // Never disrupt audit logging.
        }
    }

    /** Called from {@code RustCore.started(MinecraftServer)} after the server finishes starting. */
    public static void onServerStarted(MinecraftServer server) {
        currentServer = server;
        int n = ReportStore.countExistingReports(reportsDir());
        if (n > 0) {
            LOG.info("[ruby] {} Ruby compatibility report(s) found in ruby-reports/; you can send them to the developer (use /ruby report to zip them)", n);
        }
    }

    /** Executes {@code /ruby report} (op only): packages all reports in {@code ruby-reports/} into a zip. */
    public static int zipReportsCommand(CommandSourceStack source) {
        flush();
        Path dir = reportsDir();
        int count = ReportStore.countExistingReports(dir);
        if (count == 0) {
            source.sendSuccess(() -> Component.literal("[ruby] No compatibility reports in ruby-reports/."), false);
            return 0;
        }
        try {
            Path zip = ReportStore.zipReports(dir);
            if (zip == null) {
                source.sendSuccess(() -> Component.literal("[ruby] No compatibility reports in ruby-reports/."), false);
                return 0;
            }
            String name = zip.getFileName().toString();
            LOG.info("[ruby] packaged {} compatibility reports into ruby-reports/{}", count, name);
            source.sendSuccess(() -> Component.literal("[ruby] Packaged " + count + " report(s) to ruby-reports/" + name), true);
            return 1;
        } catch (IOException e) {
            LOG.error("[ruby] failed to package reports in ruby-reports/", e);
            source.sendFailure(Component.literal("[ruby] Failed to package reports: " + e.getMessage()));
            return 0;
        }
    }

    /** Flushes any throttled occurrence count updates to disk on server stop. */
    public static void flush() {
        DetectEngine e = engine;
        if (e != null) e.flush();
    }

    private static void logOutcome(DetectEngine.Outcome out, RegionData d, String phase) {
        if (!out.firstTime() && out.occurrences() % 100 != 0) return;
        StackClassifier.Finding f = out.finding();
        String file = out.reportFile() == null ? "ruby-reports/" : "ruby-reports/" + out.reportFile().getFileName();
        if (out.laneAdded()) {
            LOG.warn("[ruby] runtime detect: concurrent error {} from mod {} [{}] at {} ({}, count {}); "
                            + "routed subsequent work to {} (report: {})",
                    f.exceptionType(), f.modId(), f.jarName(), f.location(), regionLabel(d, phase),
                    out.occurrences(), out.lane().name, file);
        } else {
            LOG.warn("[ruby] runtime detect: concurrent error {} from mod {} [{}] at {} ({}, count {}); "
                            + "auto-lane not enabled (report: {})",
                    f.exceptionType(), f.modId(), f.jarName(), f.location(), regionLabel(d, phase),
                    out.occurrences(), file);
        }
    }

    /** Privacy-safe region label: region ID and phase only (never world/dimension name or coordinates). */
    private static String regionLabel(RegionData d, String phase) {
        String r = d == null ? "region unknown" : "region " + d.region.id;
        return phase == null || phase.isEmpty() ? r : r + " (" + phase + ")";
    }

    private static String safeTickerType(TickingBlockEntity tbe) {
        try {
            return tbe.getType();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ReportStore.EnvironmentInfo environment() {
        ReportStore.EnvironmentInfo env = cachedEnv;
        if (env != null) return env;
        Platform pf = Platform.get();
        String loaderName = pf.name();
        String loaderId = "fabric".equals(loaderName) ? "fabricloader" : "forge";
        String rubyVer = pf.modVersion("ruby");
        if (rubyVer == null) rubyVer = "1.0.0";
        Map<String, String> mods = new TreeMap<>();
        for (String id : pf.modIds()) {
            String ver = pf.modVersion(id);
            mods.put(id, ver == null ? "unknown" : ver);
        }
        env = new ReportStore.EnvironmentInfo(
                rubyVer,
                loaderName,
                pf.modVersion(loaderId),
                pf.modVersion("minecraft"),
                System.getProperty("os.name", "unknown"),
                System.getProperty("os.arch", "unknown"),
                System.getProperty("os.version", "unknown"),
                Runtime.getRuntime().availableProcessors(),
                ReportStore.EnvironmentInfo.collectRubyProperties(),
                Collections.unmodifiableMap(mods)
        );
        cachedEnv = env;
        return env;
    }

    /** Collects online player names and world folder name to ensure they are redacted if present in messages. */
    private static Collection<String> collectSecrets() {
        MinecraftServer s = currentServer;
        if (s == null) {
            Global g = Global.current();
            if (g != null) s = g.server;
        }
        if (s == null) return List.of();
        List<String> secrets = new ArrayList<>();
        try {
            String levelName = s.getWorldData().getLevelName();
            if (levelName != null && levelName.length() >= 3) secrets.add(levelName);
            if (s.getPlayerList() != null) {
                for (ServerPlayer p : s.getPlayerList().getPlayers()) {
                    String name = p.getGameProfile().getName();
                    if (name != null && name.length() >= 3) secrets.add(name);
                }
            }
        } catch (Throwable ignored) {
            // Never fail while gathering redaction hints.
        }
        return secrets;
    }
}
