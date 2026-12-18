package rustcore.detect;

import java.nio.file.Path;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import rustcore.free.Gate;

/** Attributes region concurrency failures to a mod, optionally applies a mod lane outside lockstep, and stores a deduplicated, redacted
 * local report. */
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

    /** Fast-path lookup for a work item or ticker type; returns null on a single volatile read if no lanes exist. */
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

    public Gate.Lane modLane(String modId) {
        return modId == null ? null : modLanes.get(modId);
    }

    /** Handles a region-thread exception: classifies, records a redacted report, and attaches a mod lane outside lockstep. */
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
            if (!finding.mixinFrame() && !StackClassifier.isSkippedClass(finding.className())) {
                try {
                    Class<?> faultClass = Class.forName(finding.className(), false, DetectEngine.class.getClassLoader());
                    classLanes.putIfAbsent(faultClass, lane);
                    hasLanes = true;
                    laneAttached = true;
                } catch (ClassNotFoundException | LinkageError ignored) {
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

        // Absorb only when a lane was just applied and not already held, so deterministic mod bugs still surface.
        boolean absorb = laneAttached && !alreadyHeldLane;
        return new Outcome(true, rec.firstTime(), laneAttached, absorb, rec.count(), lane, finding, rec.file());
    }

    /** Records an audit event without adding a lane. */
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
