package rustcore.ordered;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * "Never slower", one per loop owner (a free region, the cells remainder, or the level when
 * regions are off). Used by the owner's thread only: a region that changes threads hands it on through the scheduler's lock.
 * Pure Java, so the model tests run without a game (core/src/test/java/rustcore/ordered/PayModelTest.java). Frozen interface.
 * Owner: part C.
 *
 * <p>Because every kind is exact, ordered work may be switched per tick. The model does three things:
 * <ol>
 * <li><b>Per-tick flip.</b> Ticks of the owner run with ordered off as baselines: every {@link #DENSE_EVERY}th tick in the first
 * {@link #DENSE} ticks of a judge window that follows a start, a backoff or a failure, else every {@link #BASELINE_EVERY}th (after a
 * passed window the next one stays sparse: each baseline costs the full off time, more so the more ordered helps). Each baseline is paired with the mean time per
 * entity of the on ticks right before and after it, which cancels the slow drift of a horde; the window is judged on the median of
 * these paired ratios (on / off) after {@link #JUDGE} ticks (a geometric mean without the top and bottom tenth: about as robust
 * to spikes as the median, with more of the data's power). If it is not at least {@link #GAIN} below 1, the window failed. A
 * clearly slower probe ends early, at two fixed looks only: ratio above 1 + {@link #ABORT_FIRST} at {@link #LOOK_FIRST} pairs, or
 * above 1 + {@link #ABORT} at {@link #LOOK} pairs. After a failure, counted kinds (those with uses) that did not prove their own pay
 * in this window are backed off alone when another kind stays on (so a losing slab does not take the paying colliders with it);
 * otherwise ordered stays off for {@link #BACKOFF} ticks, doubled after each failure in a row (at most {@link #MAX_BACKOFF}), then
 * a new judge window starts.
 * <li><b>Per kind.</b> Uses are counted as hits and misses; the owner's extra time for a kind is counted with {@link #spent}. Each
 * kind is judged over one fixed window of {@link #KIND_JUDGE} ticks. A kind with a hit rate below 50 %, or whose overhead is above
 * what its hits saved (the original's time, sampled on misses), or that cost time and was never used, is off for {@link #KIND_OFF}
 * ticks, doubled after each failure of the same kind in a row (at most {@link #MAX_BACKOFF}; back to KIND_OFF only after a pass over
 * a full window), then judged again over a new window. Like the tick judge it looks early only at two fixed points
 * ({@link #KIND_PROBE} and {@link #KIND_LOOK} ticks, with at least 256 uses) and only with a wide margin ({@link #KIND_ABORT_FIRST},
 * {@link #KIND_ABORT}), so that a kind that pays is not thrown out by one noisy short sample.
 * <li><b>Memory.</b> All owners together hold at most -Druby.ordered.maxMB (default 64) of ordered memory; above it no new job
 * is made ({@link #reserve}).
 * </ol>
 */
public final class PayModel {
    /** Miss reasons, counted per kind. */
    public static final int MISS_NOT_READY = 0, MISS_CHANGED = 1, MISS_OUTSIDE = 2, MISS_KEY = 3, MISS_OTHER = 4;
    static final int REASONS = 5;

    public static final int BASELINE_EVERY = 32;
    public static final int JUDGE = 600, BACKOFF = 1200, MAX_BACKOFF = 1200 * 32;
    /** The dense start of a judge window: a baseline every DENSE_EVERY ticks for DENSE ticks (a multiple of BASELINE_EVERY). */
    public static final int DENSE = 192, DENSE_EVERY = 8;
    /** The two early looks, in pairs. */
    public static final int LOOK_FIRST = 8, LOOK = 16;
    /**
     * GAIN 1 %: in a simulation with tick noise 0.15 and slow drift, a real 7 % gain spent 6 % of its ticks backed off (36 % with the
     * old 3 % bar and unpaired medians), and slow kinds (x1.02 to x1.50) still cost under 1 % (PayModelTest).
     */
    public static final double GAIN = 0.01, ABORT_FIRST = 0.25, ABORT = 0.10;
    public static final int KIND_OFF = 400, KIND_PROBE = 20, KIND_LOOK = 80, KIND_JUDGE = 200;
    /** Early end of a kind window: overhead above (1 + this) times what was saved, at KIND_PROBE and at KIND_LOOK ticks. */
    public static final double KIND_ABORT_FIRST = 0.5, KIND_ABORT = 0.25;
    /** Fewer ticked entities than this: the tick tells nothing about the cost per entity and is not sampled. */
    public static final int MIN_SAMPLE = 16;
    /** Fewer ticked entities than this in the loop: no look-ahead window (plan section 10). */
    public static final int MIN_WINDOW = 64;
    public static final long MAX_BYTES = Math.max(0, Long.getLong(rustcore.RubyProperties.key("ruby.ordered.maxMB"), 64L)) << 20;
    private static final AtomicLong BYTES = new AtomicLong();
    private static final Kind[] KINDS = Kind.values();

    // Per-tick flip, one judge window.
    private final double[] onSamples = new double[JUDGE], offSamples = new double[JUDGE / DENSE_EVERY + 8];
    private int onN, offN;
    /** Paired ratios: mean of the on ticks around a baseline / that baseline. */
    private final double[] ratios = new double[JUDGE / DENSE_EVERY + 8];
    private int pairs;
    /** The last on sample, the baseline waiting for its next on sample (NaN: none), and the on sample before that baseline. */
    private double lastOn = Double.NaN, pendingOff = Double.NaN, onBeforeOff = Double.NaN;
    private long judgeFrom = Long.MIN_VALUE, offUntil = Long.MIN_VALUE;
    private int failures;
    /**
     * A failure says nothing about a crowd much larger than the one it was measured with (a farm or a raid that fills up during a
     * backoff of up to 32 minutes). So an owner that ticks at least GROWN times as many entities as at its last failure, and at
     * least MIN_WINDOW, for GROWN_TICKS ticks in a row is judged afresh. Each such retry that fails raises the bar again.
     */
    public static final int GROWN = 2, GROWN_TICKS = 20;
    private int failedAt, grownTicks;
    /** Whether the current judge window starts dense: false only after a passed window. */
    private boolean dense = true;
    private boolean current;
    private final boolean[] allowed = new boolean[KINDS.length];

    // Per kind.
    private final long[] kindOffUntil = new long[KINDS.length], kindFrom = new long[KINDS.length];
    /** Failures of each kind in a row (its off time doubles), whether it was used in this judge window, and whether it proved its pay there. */
    private final int[] kindFailures = new int[KINDS.length];
    private final boolean[] usedInWindow = new boolean[KINDS.length], paidInWindow = new boolean[KINDS.length];
    private final long[] hits = new long[KINDS.length], checkNanos = new long[KINDS.length], spentNanos = new long[KINDS.length];
    private final long[][] misses = new long[KINDS.length][REASONS];
    private final long[] vanillaNanos = new long[KINDS.length], vanillaN = new long[KINDS.length];

    // For the report (-Druby.ordered.report and tools/ordered/compare.js flip), summed until read.
    private long repOnTicks, repOffTicks, repBackoffTicks, repPassed, repFailed;
    private double lastMedianOn = Double.NaN, lastMedianOff = Double.NaN, lastRatio = Double.NaN;
    private final long[] repHits = new long[KINDS.length], repMisses = new long[KINDS.length], repKindOff = new long[KINDS.length];

    public PayModel() {
        Arrays.fill(kindOffUntil, Long.MIN_VALUE);
        Arrays.fill(kindFrom, Long.MIN_VALUE);
    }

    /** Whether the coming tick of this owner runs with ordered work (false on baseline ticks and while backed off). */
    public boolean tickOn(long tick) {
        if (judgeFrom == Long.MIN_VALUE) judgeFrom = tick;
        boolean on;
        if (tick < offUntil) {
            on = false;
        } else {
            if (offUntil != Long.MIN_VALUE && judgeFrom < offUntil) startJudge(tick);
            // Counted from the start of the judge window, so that a probe has its first baseline tick at once.
            long age = tick - judgeFrom;
            on = Math.floorMod(age, dense && age < DENSE ? DENSE_EVERY : BASELINE_EVERY) != 0;
        }
        current = on;
        for (Kind k : KINDS) {
            int i = k.ordinal();
            boolean ok = on && OrderedFlag.kind(k) && tick >= kindOffUntil[i];
            if (ok && kindFrom[i] < kindOffUntil[i] && kindOffUntil[i] != Long.MIN_VALUE) {
                // The end of an off period: a new window with fresh counts.
                clearKind(i);
                kindFrom[i] = tick;
            }
            if (ok && kindFrom[i] == Long.MIN_VALUE) kindFrom[i] = tick;
            allowed[i] = ok;
        }
        return on;
    }

    /** Whether the current tick runs with ordered work. */
    public boolean on() {
        return current;
    }

    private final int[] uses = new int[KINDS.length];

    /** Counts a use of the kind and returns the new count (for 1-in-N sampling; owner thread only, so nothing is shared). */
    public int use(Kind k) {
        return ++uses[k.ordinal()];
    }

    /** Whether this kind may be used in the current tick. */
    public boolean kindOn(Kind k) {
        return allowed[k.ordinal()];
    }

    /** A use of a precomputed or skipped answer; checkNanos is the time of the check (0 when not timed). */
    public void hit(Kind k, long checkNanos) {
        int i = k.ordinal();
        hits[i]++;
        usedInWindow[i] = true;
        this.checkNanos[i] += Math.max(0, checkNanos);
    }

    /** The original ran; vanillaNanos is its time when measured, else -1. */
    public void miss(Kind k, int reason, long vanillaNanos) {
        int i = k.ordinal();
        misses[i][reason < 0 || reason >= REASONS ? MISS_OTHER : reason]++;
        usedInWindow[i] = true;
        if (vanillaNanos >= 0) {
            this.vanillaNanos[i] += vanillaNanos;
            vanillaN[i]++;
        }
    }

    /** The original's time for one use, measured where it ran anyway (an audit, a sampled miss). */
    public void vanilla(Kind k, long nanos) {
        int i = k.ordinal();
        if (nanos < 0) return;
        vanillaNanos[i] += nanos;
        vanillaN[i]++;
    }

    /** Owner time spent for a kind outside the use sites (gather, submit, inline fills, wasted work). */
    public void spent(Kind k, long nanos) {
        if (nanos <= 0) return;
        spentNanos[k.ordinal()] += nanos;
        usedInWindow[k.ordinal()] = true;
    }

    /** End of the entity phase of one tick. {@code entities} is the number of entities ticked in it. */
    public void tickEnd(long tick, boolean wasOn, long entityPhaseNanos, int entities) {
        if (tick < offUntil) {
            repBackoffTicks++;
        } else {
            if (wasOn) repOnTicks++;
            else repOffTicks++;
            boolean newPair = false;
            if (entities >= MIN_SAMPLE && entityPhaseNanos > 0) {
                double perEntity = (double) entityPhaseNanos / entities;
                if (wasOn) {
                    if (onN < onSamples.length) onSamples[onN++] = perEntity;
                    if (!Double.isNaN(pendingOff)) {
                        double around = Double.isNaN(onBeforeOff) ? perEntity : (onBeforeOff + perEntity) / 2;
                        if (pairs < ratios.length) ratios[pairs++] = around / pendingOff;
                        pendingOff = Double.NaN;
                        newPair = true;
                    }
                    lastOn = perEntity;
                } else {
                    if (offN < offSamples.length) offSamples[offN++] = perEntity;
                    pendingOff = perEntity;
                    onBeforeOff = lastOn;
                }
            }
            judge(tick, newPair);
        }
        for (Kind k : KINDS) judgeKind(k.ordinal(), tick);
        ticked = entities;
        if (failedAt > 0 && entities >= Math.max(MIN_WINDOW, (long) failedAt * GROWN)) {
            if (++grownTicks >= GROWN_TICKS) retryGrown(tick + 1);
        } else {
            grownTicks = 0;
        }
    }

    /** Entities ticked in the last tick, for {@link #failedAt}. */
    private int ticked;

    /** Forgets every backoff: the owner is judged afresh from tick on. */
    private void retryGrown(long tick) {
        grownTicks = failedAt = failures = 0;
        offUntil = Long.MIN_VALUE;
        for (int i = 0; i < KINDS.length; i++) {
            if (kindOffUntil[i] == Long.MIN_VALUE) continue;
            kindOffUntil[i] = Long.MIN_VALUE;
            kindFailures[i] = 0;
            clearKind(i);
            kindFrom[i] = Long.MIN_VALUE;
        }
        startJudge(tick);
    }

    private void judge(long tick, boolean newPair) {
        long age = tick - judgeFrom;
        boolean full = age >= JUDGE;
        if (pairs < 4) {
            // Too few samples (few entities): a window without data passes, so that a quiet owner does not flip for nothing.
            if (full) {
                boolean wasDense = dense;
                startJudge(tick + 1);
                dense = wasDense;
            }
            return;
        }
        // Two fixed early looks instead of a test at every new sample, so the chance of a false abort stays fixed.
        if (!full && !(newPair && (pairs == LOOK_FIRST || pairs == LOOK))) return;
        double ratio = trimmed(ratios, pairs);
        lastRatio = ratio;
        lastMedianOn = median(onSamples, onN);
        lastMedianOff = median(offSamples, offN);
        if (!full) {
            if (ratio > 1 + (pairs == LOOK_FIRST ? ABORT_FIRST : ABORT)) fail(tick);
            return;
        }
        if (ratio <= 1 - GAIN) {
            failures = failedAt = 0;
            repPassed++;
            startJudge(tick + 1);
            dense = false;
        } else {
            fail(tick);
        }
    }

    private void fail(long tick) {
        repFailed++;
        if (blameKinds(tick)) {
            // Only the kinds that did not prove their pay go off; the others are judged again at once.
            startJudge(tick + 1);
            return;
        }
        long wait = Math.min((long) MAX_BACKOFF, (long) BACKOFF << Math.min(failures, 20));
        failures++;
        failedAt = Math.max(1, Math.max(failedAt, ticked));
        offUntil = tick + 1 + wait;
        startJudge(offUntil);
    }

    /**
     * After a failed window: backs off the counted kinds that were used in it without proving their pay, when some other kind stays
     * on (a kind that proved its pay, or one without use counts, as crowd and path are). Returns false when there is nothing to blame
     * alone, and the whole tick backs off.
     */
    private boolean blameKinds(long tick) {
        boolean blamed = false, other = false;
        for (Kind k : KINDS) {
            int i = k.ordinal();
            if (!OrderedFlag.kind(k) || tick < kindOffUntil[i]) continue;
            if (usedInWindow[i] && !paidInWindow[i]) blamed = true;
            else other = true;
        }
        if (!blamed || !other) return false;
        for (Kind k : KINDS) {
            int i = k.ordinal();
            if (OrderedFlag.kind(k) && tick >= kindOffUntil[i] && usedInWindow[i] && !paidInWindow[i]) kindOff(i, tick);
        }
        return true;
    }

    /** A new judge window; dense unless the caller (a pass) says otherwise afterwards. */
    private void startJudge(long tick) {
        judgeFrom = tick;
        dense = true;
        onN = offN = pairs = 0;
        lastOn = pendingOff = onBeforeOff = Double.NaN;
        Arrays.fill(usedInWindow, false);
        Arrays.fill(paidInWindow, false);
    }

    /** Turns kind i off from tick on; the off time doubles with each failure in a row. */
    private void kindOff(int i, long tick) {
        repKindOff[i]++;
        failedAt = Math.max(1, Math.max(failedAt, ticked));
        long wait = Math.min((long) MAX_BACKOFF, (long) KIND_OFF << Math.min(kindFailures[i], 20));
        kindFailures[i]++;
        kindOffUntil[i] = tick + 1 + wait;
        clearKind(i);
        kindFrom[i] = Long.MIN_VALUE;
    }

    private void judgeKind(int i, long tick) {
        if (kindFrom[i] == Long.MIN_VALUE || tick < kindOffUntil[i]) return;
        long age = tick - kindFrom[i] + 1;
        boolean end = age >= KIND_JUDGE;
        // Two fixed early looks, not one every few ticks: hits are counted per read, so 256 come within one tick, and a test at every
        // short sample would throw out a paying kind on noise again and again (the multiple-looks problem the tick judge avoids too).
        if (!end && age != KIND_PROBE && age != KIND_LOOK) return;
        long misses = 0;
        for (long m : this.misses[i]) misses += m;
        long uses = hits[i] + misses;
        if (!end && uses < 256) return;
        double margin = end ? 0 : age == KIND_PROBE ? KIND_ABORT_FIRST : KIND_ABORT;
        boolean off = false;
        // The hit rate is a count, not a time: no noise margin needed.
        if (uses >= 8 && hits[i] * 2 < uses) off = true;
        boolean measured = false;
        if (vanillaN[i] > 0) {
            double saved = hits[i] * ((double) vanillaNanos[i] / vanillaN[i]);
            if (spentNanos[i] + checkNanos[i] > saved * (1 + margin)) off = true;
            else measured = hits[i] > 0;
        }
        if (uses == 0 && spentNanos[i] > 0 && end) off = true;
        if (!end && !off) return;
        repHits[i] += hits[i];
        repMisses[i] += misses;
        if (off) {
            paidInWindow[i] = false;
            kindOff(i, tick);
            return;
        }
        // A pass over a full window: only now the doubling of the off time starts again.
        if (measured) {
            paidInWindow[i] = true;
            kindFailures[i] = 0;
        }
        clearKind(i);
        kindFrom[i] = tick + 1;
    }

    private void clearKind(int i) {
        hits[i] = checkNanos[i] = spentNanos[i] = vanillaNanos[i] = vanillaN[i] = 0;
        Arrays.fill(misses[i], 0);
    }

    /** Geometric mean of the n values without the lowest and highest tenth. */
    static double trimmed(double[] a, int n) {
        double[] c = Arrays.copyOf(a, n);
        Arrays.sort(c);
        int cut = n / 10;
        double sum = 0;
        for (int i = cut; i < n - cut; i++) sum += Math.log(c[i]);
        return Math.exp(sum / (n - 2 * cut));
    }

    static double median(double[] a, int n) {
        double[] c = Arrays.copyOf(a, n);
        Arrays.sort(c);
        return n % 2 == 1 ? c[n / 2] : (c[n / 2 - 1] + c[n / 2]) / 2;
    }

    /**
     * Carries the backoff of {@code from} (at its tick {@code fromTick}) over to this model (at its tick {@code tick}): a free region
     * that a split or merge made starts with what its parent learned, not with a fresh probe. Only the remaining off times and the
     * failure count; this model's own samples stay. Reads {@code from} without its owner's thread: the values are only a hint.
     */
    public void inherit(PayModel from, long fromTick, long tick) {
        // Compared before the subtraction: "never off" is Long.MIN_VALUE, and MIN_VALUE - fromTick overflows to "off for ever".
        long off = from.offUntil, left = off > fromTick ? off - fromTick : 0;
        if (left > 0 && tick + left > offUntil) offUntil = tick + left;
        failures = Math.max(failures, from.failures);
        failedAt = Math.max(failedAt, from.failedAt);
        for (int i = 0; i < KINDS.length; i++) {
            long kindOff = from.kindOffUntil[i], kindLeft = kindOff > fromTick ? kindOff - fromTick : 0;
            if (kindLeft > 0 && tick + kindLeft > kindOffUntil[i]) kindOffUntil[i] = tick + kindLeft;
        }
    }

    /** Whether ordered is backed off at this tick (all ticks off). */
    public boolean backedOff(long tick) {
        return tick < offUntil;
    }

    /** One line for the log, then the report counts start again. Read by tools/ordered/compare.js flip. */
    public String report() {
        StringBuilder s = new StringBuilder(String.format(Locale.ROOT, "on=%d off=%d backoff=%d passed=%d failed=%d medianOn=%.0f medianOff=%.0f paired=%.3f",
            repOnTicks, repOffTicks, repBackoffTicks, repPassed, repFailed, lastMedianOn, lastMedianOff, lastRatio));
        for (Kind k : KINDS) {
            int i = k.ordinal();
            if (repHits[i] + repMisses[i] + repKindOff[i] == 0) continue;
            s.append(' ').append(k.id).append('=').append(repHits[i]).append('/').append(repHits[i] + repMisses[i]).append(",off").append(repKindOff[i]);
        }
        repOnTicks = repOffTicks = repBackoffTicks = repPassed = repFailed = 0;
        Arrays.fill(repHits, 0);
        Arrays.fill(repMisses, 0);
        Arrays.fill(repKindOff, 0);
        return s.toString();
    }

    // Memory, shared by all owners.

    /** Takes {@code bytes} of the ordered memory budget; false (and nothing taken) when the cap would be passed. */
    public static boolean reserve(long bytes) {
        while (true) {
            long now = BYTES.get();
            if (now + bytes > MAX_BYTES) return false;
            if (BYTES.compareAndSet(now, now + bytes)) return true;
        }
    }

    public static void release(long bytes) {
        BYTES.addAndGet(-bytes);
    }

    public static long bytes() {
        return BYTES.get();
    }
}
