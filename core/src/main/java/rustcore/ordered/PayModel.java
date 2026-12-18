package rustcore.ordered;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/** Uses paired on/off ticks to keep ordered work worthwhile, with per-kind gates and a shared memory cap.
 * Threading: updated only by the loop owner; regions transfer it under the scheduler lock. */
public final class PayModel {
    public static final int MISS_NOT_READY = 0, MISS_CHANGED = 1, MISS_OUTSIDE = 2, MISS_KEY = 3, MISS_OTHER = 4;
    static final int REASONS = 5;

    public static final int BASELINE_EVERY = 32;
    public static final int JUDGE = 600, BACKOFF = 1200, MAX_BACKOFF = 1200 * 32;
    public static final int DENSE = 192, DENSE_EVERY = 8;
    public static final int LOOK_FIRST = 8, LOOK = 16;
    public static final double GAIN = 0.01, ABORT_FIRST = 0.25, ABORT = 0.10;
    public static final int KIND_OFF = 400, KIND_PROBE = 20, KIND_LOOK = 80, KIND_JUDGE = 200;
    public static final double KIND_ABORT_FIRST = 0.5, KIND_ABORT = 0.25;
    public static final int MIN_SAMPLE = 16;
    public static final int MIN_WINDOW = 64;
    public static final long MAX_BYTES = Math.max(0, Long.getLong(rustcore.RubyProperties.key("ruby.ordered.maxMB"), 64L)) << 20;
    private static final AtomicLong BYTES = new AtomicLong();
    private static final Kind[] KINDS = Kind.values();

    private final double[] onSamples = new double[JUDGE], offSamples = new double[JUDGE / DENSE_EVERY + 8];
    private int onN, offN;
    private final double[] ratios = new double[JUDGE / DENSE_EVERY + 8];
    private int pairs;
    private double lastOn = Double.NaN, pendingOff = Double.NaN, onBeforeOff = Double.NaN;
    private long judgeFrom = Long.MIN_VALUE, offUntil = Long.MIN_VALUE;
    private int failures;
    /** Resets backoff if entity count grows by GROWNx for GROWN_TICKS consecutive ticks. */
    public static final int GROWN = 2, GROWN_TICKS = 20;
    private int failedAt, grownTicks;
    private boolean dense = true;
    private boolean current;
    private final boolean[] allowed = new boolean[KINDS.length];

    private final long[] kindOffUntil = new long[KINDS.length], kindFrom = new long[KINDS.length];
    private final int[] kindFailures = new int[KINDS.length];
    private final boolean[] usedInWindow = new boolean[KINDS.length], paidInWindow = new boolean[KINDS.length];
    private final long[] hits = new long[KINDS.length], checkNanos = new long[KINDS.length], spentNanos = new long[KINDS.length];
    private final long[][] misses = new long[KINDS.length][REASONS];
    private final long[] vanillaNanos = new long[KINDS.length], vanillaN = new long[KINDS.length];

    private long repOnTicks, repOffTicks, repBackoffTicks, repPassed, repFailed;
    private double lastMedianOn = Double.NaN, lastMedianOff = Double.NaN, lastRatio = Double.NaN;
    private final long[] repHits = new long[KINDS.length], repMisses = new long[KINDS.length], repKindOff = new long[KINDS.length];

    public PayModel() {
        Arrays.fill(kindOffUntil, Long.MIN_VALUE);
        Arrays.fill(kindFrom, Long.MIN_VALUE);
    }

    /** Decides whether this tick runs ordered work (false on baseline ticks and during backoff). */
    public boolean tickOn(long tick) {
        if (judgeFrom == Long.MIN_VALUE) judgeFrom = tick;
        boolean on;
        if (tick < offUntil) {
            on = false;
        } else {
            if (offUntil != Long.MIN_VALUE && judgeFrom < offUntil) startJudge(tick);
            long age = tick - judgeFrom;
            on = Math.floorMod(age, dense && age < DENSE ? DENSE_EVERY : BASELINE_EVERY) != 0;
        }
        current = on;
        for (Kind k : KINDS) {
            int i = k.ordinal();
            boolean ok = on && OrderedFlag.kind(k) && tick >= kindOffUntil[i];
            if (ok && kindFrom[i] < kindOffUntil[i] && kindOffUntil[i] != Long.MIN_VALUE) {
                clearKind(i);
                kindFrom[i] = tick;
            }
            if (ok && kindFrom[i] == Long.MIN_VALUE) kindFrom[i] = tick;
            allowed[i] = ok;
        }
        return on;
    }

    public boolean on() {
        return current;
    }

    private final int[] uses = new int[KINDS.length];

    public int use(Kind k) {
        return ++uses[k.ordinal()];
    }

    public boolean kindOn(Kind k) {
        return allowed[k.ordinal()];
    }

    public void hit(Kind k, long checkNanos) {
        int i = k.ordinal();
        hits[i]++;
        usedInWindow[i] = true;
        this.checkNanos[i] += Math.max(0, checkNanos);
    }

    public void miss(Kind k, int reason, long vanillaNanos) {
        int i = k.ordinal();
        misses[i][reason < 0 || reason >= REASONS ? MISS_OTHER : reason]++;
        usedInWindow[i] = true;
        if (vanillaNanos >= 0) {
            this.vanillaNanos[i] += vanillaNanos;
            vanillaN[i]++;
        }
    }

    public void vanilla(Kind k, long nanos) {
        int i = k.ordinal();
        if (nanos < 0) return;
        vanillaNanos[i] += nanos;
        vanillaN[i]++;
    }

    public void spent(Kind k, long nanos) {
        if (nanos <= 0) return;
        spentNanos[k.ordinal()] += nanos;
        usedInWindow[k.ordinal()] = true;
    }

    /** Records entity-phase timing, updates paired on/off ratios, and evaluates tick and kind gates. */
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

    private int ticked;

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
            if (full) {
                boolean wasDense = dense;
                startJudge(tick + 1);
                dense = wasDense;
            }
            return;
        }
        // Use fixed early-look checkpoints to avoid multiple-testing false aborts.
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
            startJudge(tick + 1);
            return;
        }
        long wait = Math.min((long) MAX_BACKOFF, (long) BACKOFF << Math.min(failures, 20));
        failures++;
        failedAt = Math.max(1, Math.max(failedAt, ticked));
        offUntil = tick + 1 + wait;
        startJudge(offUntil);
    }

    /** On window failure, backs off only unproven kinds if another kind stays on; else backs off the whole tick. */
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

    private void startJudge(long tick) {
        judgeFrom = tick;
        dense = true;
        onN = offN = pairs = 0;
        lastOn = pendingOff = onBeforeOff = Double.NaN;
        Arrays.fill(usedInWindow, false);
        Arrays.fill(paidInWindow, false);
    }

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
        // Fixed checkpoints avoid repeated-sampling noise aborts.
        if (!end && age != KIND_PROBE && age != KIND_LOOK) return;
        long misses = 0;
        for (long m : this.misses[i]) misses += m;
        long uses = hits[i] + misses;
        if (!end && uses < 256) return;
        double margin = end ? 0 : age == KIND_PROBE ? KIND_ABORT_FIRST : KIND_ABORT;
        boolean off = false;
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

    /** Copies remaining backoff and failure counts from a parent region as a lock-free hint. */
    public void inherit(PayModel from, long fromTick, long tick) {
        // Guard against Long.MIN_VALUE - fromTick underflow.
        long off = from.offUntil, left = off > fromTick ? off - fromTick : 0;
        if (left > 0 && tick + left > offUntil) offUntil = tick + left;
        failures = Math.max(failures, from.failures);
        failedAt = Math.max(failedAt, from.failedAt);
        for (int i = 0; i < KINDS.length; i++) {
            long kindOff = from.kindOffUntil[i], kindLeft = kindOff > fromTick ? kindOff - fromTick : 0;
            if (kindLeft > 0 && tick + kindLeft > kindOffUntil[i]) kindOffUntil[i] = tick + kindLeft;
        }
    }

    public boolean backedOff(long tick) {
        return tick < offUntil;
    }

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


    /** Atomically reserves bytes from the global ordered memory cap; returns false if exceeded. */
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
