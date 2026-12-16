package rustcore.detect;

import java.nio.file.Path;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import rustcore.free.Gate;

/**
 * Pure-Java runtime concurrency detector and dynamic mod-lane coordinator.
 *
 * <p>Hot-path cost when no concurrency issue has been seen: a single volatile boolean read ({@link #hasLanes()}).
 * When a concurrency exception occurs on a region thread:
 * <ol>
 *   <li>Classifies the stack to locate the first non-Minecraft/loader/Ruby frame, its mod ID, and jar name.</li>
 *   <li>In non-lockstep mode (when auto-lane is enabled), creates/reuses a {@link Gate.Lane} named after the mod
 *       and attaches it to the faulting mod work class / ticker type so subsequent ticks serialize on that lane.</li>
 *   <li>Writes a deduplicated, privacy-sanitized report to {@code ruby-reports/}.</li>
 * </ol>
 */
public final class DetectEngine {
    public record Outcome(
            boolean handled,
            boolean firstTime,
            boolean laneAdded,
            boolean absorbException,
            long occurrences,
            Gate.Lane lane,
            StackClassifier.Finding finding,
            Path reportFile
    ) {
        public static final Outcome IGNORED = new Outcome(false, false, false, false, 0, null, null, null);
    }

    private final boolean detectOn;
    private final boolean laneOn;
    private final boolean shortHold;
    private final ReportStore store;
    private final StackClassifier.ModResolver modResolver;
    private final StackClassifier.MixinResolver mixinResolver;

    /** Fast-path guard: false until at least one dynamic lane is registered. */
    private volatile boolean hasLanes;
    private final ConcurrentHashMap<String, Gate.Lane> modLanes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, Gate.Lane> classLanes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Gate.Lane> tickerTypeLanes = new ConcurrentHashMap<>();

    public DetectEngine(boolean detectOn, boolean laneOn, boolean shortHold, Path reportsDir,
                        StackClassifier.ModResolver modResolver, StackClassifier.MixinResolver mixinResolver) {
        this.detectOn = detectOn;
        this.laneOn = detectOn && laneOn;
        this.shortHold = shortHold;
        this.store = new ReportStore(reportsDir);
        this.modResolver = modResolver;
        this.mixinResolver = mixinResolver != null ? mixinResolver : StackClassifier.MixinResolver.NONE;
    }

    public boolean detectOn() {
        return detectOn;
    }

    public boolean laneOn() {
        return laneOn;
    }

    public boolean hasLanes() {
        return hasLanes;
    }

    public ReportStore store() {
        return store;
    }

    /**
     * Fast-path lookup for a work item (Block, Fluid, Entity, BlockEntity, or TickingBlockEntity).
     * Returns {@code null} immediately with one volatile read when no dynamic lanes have been installed.
     */
    public Gate.Lane laneFor(Object work, String tickerType) {
        if (!hasLanes) return null;
        if (work != null) {
            Gate.Lane direct = classLanes.get(work.getClass());
            if (direct != null) return direct;
        }
        if (tickerType != null) {
            Gate.Lane byTicker = tickerTypeLanes.get(tickerType);
            if (byTicker != null) return byTicker;
        }
        return null;
    }

    /** Returns the dynamic lane created for {@code modId}, or null if none exists. */
    public Gate.Lane modLane(String modId) {
        return modId == null ? null : modLanes.get(modId);
    }

    /**
     * Handles an exception caught on a region thread.
     *
     * @param thrown          the thrown exception (may be wrapped in ReportedException)
     * @param regionLabel     privacy-safe region identifier (e.g. "region 5", never a world name or coordinates)
     * @param lockstep        true if the server is in lockstep (對表) mode; auto-lane is disabled in lockstep
     * @param workClass       optional class of the work item being ticked (Block/Entity/Fluid/BlockEntity)
     * @param tickerType      optional registry type string for a TickingBlockEntity (e.g. "create:track_observer")
     * @param alreadyHeldLane true if the current thread already held the dynamic lane for this work item before throwing
     * @param env             environment snapshot for the report
     * @param extraSecrets    optional extra strings (online player names, world name) to redact
     */
    public Outcome onException(Throwable thrown, String regionLabel, boolean lockstep,
                               Class<?> workClass, String tickerType, boolean alreadyHeldLane,
                               ReportStore.EnvironmentInfo env, Collection<String> extraSecrets) {
        if (!detectOn || thrown == null) return Outcome.IGNORED;
        Throwable root = StackClassifier.unwrap(thrown);
        if (!StackClassifier.isConcurrencyError(root)) return Outcome.IGNORED;

        StackClassifier.Finding finding = StackClassifier.classify(root, modResolver, mixinResolver);
        if (finding == null) return Outcome.IGNORED;

        boolean canAddLane = laneOn && !lockstep && !"minecraft".equals(finding.modId());
        String laneReason = null;
        Gate.Lane lane = null;
        boolean laneAttached = false;

        if (canAddLane) {
            lane = modLanes.computeIfAbsent(finding.modId(), id -> new Gate.Lane("detect-" + id, shortHold));
            if (workClass != null && !StackClassifier.isSkippedClass(workClass.getName())) {
                classLanes.put(workClass, lane);
                hasLanes = true;
                laneAttached = true;
            }
            if (tickerType != null && !tickerType.isEmpty() && !tickerType.startsWith("minecraft:")) {
                tickerTypeLanes.put(tickerType, lane);
                hasLanes = true;
                laneAttached = true;
            }
            // If the faulting frame itself is a loadable non-skipped mod class, register it too.
            if (!finding.mixinFrame() && !StackClassifier.isSkippedClass(finding.className())) {
                try {
                    Class<?> faultClass = Class.forName(finding.className(), false, DetectEngine.class.getClassLoader());
                    classLanes.putIfAbsent(faultClass, lane);
                    hasLanes = true;
                    laneAttached = true;
                } catch (ClassNotFoundException | LinkageError ignored) {
                    // Class not visible to this loader; workClass / tickerType still covers it.
                }
            }
            if (!laneAttached) {
                laneReason = "no mod work class or ticker type to bind lane";
                lane = null;
            }
        } else if (!laneOn) {
            laneReason = "disabled by -Druby.detect.lane=off";
        } else if (lockstep) {
            laneReason = "lockstep mode (report only)";
        } else {
            laneReason = "no mod frame on stack";
        }

        ReportStore.RecordResult rec = store.record(
                finding,
                regionLabel,
                laneAttached,
                lane != null ? lane.name : null,
                laneReason,
                env,
                extraSecrets
        );

        // Absorb only when we actively mitigated (or just installed a lane) in non-lockstep mode
        // AND the thread did not already hold that lane (so a deterministic mod bug is never silently swallowed).
        boolean absorb = laneAttached && !alreadyHeldLane;
        return new Outcome(true, rec.firstTime(), laneAttached, absorb, rec.count(), lane, finding, rec.file());
    }

    /** Records an existing AUDIT event (e.g., entity double-tick) without auto-adding a lane. */
    public Outcome onAudit(String auditName, Throwable stackHolder, String regionLabel,
                           ReportStore.EnvironmentInfo env, Collection<String> extraSecrets) {
        if (!detectOn || stackHolder == null) return Outcome.IGNORED;
        StackClassifier.Finding raw = StackClassifier.classify(stackHolder, modResolver, mixinResolver);
        if (raw == null) return Outcome.IGNORED;
        StackClassifier.Finding finding = new StackClassifier.Finding(
                raw.modId(), raw.jarName(), raw.className(), raw.methodName(),
                auditName, raw.exceptionMessage(), raw.stack(), raw.mixinFrame());
        ReportStore.RecordResult rec = store.record(
                finding, regionLabel, false, null, "audit event (report only)", env, extraSecrets);
        return new Outcome(true, rec.firstTime(), false, false, rec.count(), null, finding, rec.file());
    }

    public void flush() {
        if (detectOn) store.flush();
    }
}
