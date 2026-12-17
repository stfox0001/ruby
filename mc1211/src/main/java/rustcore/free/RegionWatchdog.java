package rustcore.free;

import com.mojang.logging.LogUtils;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.slf4j.Logger;

/**
 * WATCHDOG: per-region stall detector of part 1e. One low-priority daemon thread looks at every pool thread's {@link Stall.Slot} a few
 * times per second; a region tick that has run longer than -Druby.free.stallMs (default 10000; 0 turns this off) is logged once: the
 * region (id, level, sections, block bounds), the phase of its tick and the entity, block entity, chunk or block event it was on, how
 * the thread stands in the gate (what it holds, what it waits for, who keeps that from being granted), and the full stack of that region
 * thread. When that tick ends at last, one more line says so. Nothing is stopped, slowed or changed: the monitor only reads.
 *
 * <p>The region ticks pay two opaque stores per tick (the slot) and one per phase, entity, block entity, ticking chunk and block event
 * (plain moves on x86: no fence). Without part 1e or with stallMs=0, {@link #ON} is false and the stores are left out by the JIT.
 *
 * <p>A stall of the whole server (the Server thread not finishing its loop, a window that cannot open) is still handled by the original
 * ServerWatchdog (max-tick-time) alone; this class does not touch it.
 */
public final class RegionWatchdog extends Thread {
    private static final Logger LOG = LogUtils.getLogger();
    /** How long one region tick may run before it is reported. */
    static final long LIMIT_NS = Math.max(0L, Long.getLong(rustcore.RubyProperties.key("ruby.free.stallMs"), 10_000L)) * 1_000_000L;
    /** Part 1e with a limit: pool threads mark their ticks, region ticks note their phase and what they are on. */
    public static final boolean ON = Global.THREADS && LIMIT_NS > 0;
    /** Stack frames of the stalled thread written to the log at most. */
    private static final int FRAMES = Math.max(16, Integer.getInteger(rustcore.RubyProperties.key("ruby.free.stallFrames"), 512));

    private static final VarHandle PHASE, AT, STEPS;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            PHASE = l.findVarHandle(RegionData.class, "watchPhase", String.class);
            AT = l.findVarHandle(RegionData.class, "watchAt", Object.class);
            STEPS = l.findVarHandle(RegionData.class, "watchSteps", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** The ticking thread: the phase of its region tick begins (also forgets what the last phase was on). */
    static void phase(RegionData d, String phase) {
        PHASE.setOpaque(d, phase);
        AT.setOpaque(d, null);
    }

    /** The ticking thread: the entity, block entity ticker, chunk position or block event it runs next. */
    static void at(RegionData d, Object what) {
        AT.setOpaque(d, what);
        // Only the ticking thread writes: a plain add, published opaque (no fence, no lock prefix).
        STEPS.setOpaque(d, (long) STEPS.getOpaque(d) + 1);
    }

    /** Item 10: the steps of a region (see RegionData.watchSteps), from any thread. */
    static long stepsOf(RegionData d) {
        return (long) STEPS.getOpaque(d) + d.cellSteps.sum();
    }

    /**
     * Item 10: the region ticks that run now, one line each (thread, region, how long, phase, what it is on), for the Server thread's
     * note while it waits for the park.
     */
    static String running(Scheduler scheduler, long now) {
        StringBuilder b = new StringBuilder();
        for (RegionThread t : scheduler.watched()) {
            long began = t.watch.began();
            if (began == 0 || !(t.watch.what() instanceof RegionData d)) continue;
            b.append("\n\t").append(t.getName()).append(": ").append(region(d))
                .append(String.format(java.util.Locale.ROOT, ", tick running %.1f s, %d steps so far", (now - began) / 1e9, stepsOf(d)))
                .append(", phase ").append(phaseOf(d));
            Object at = atOf(d);
            if (at != null) b.append(", on ").append(describe(at));
        }
        return b.length() == 0 ? " (no region tick running)" : b.toString();
    }

    static String phaseOf(RegionData d) {
        return (String) PHASE.getOpaque(d);
    }

    static Object atOf(RegionData d) {
        return AT.getOpaque(d);
    }

    private final Scheduler scheduler;
    private final Stall stall = new Stall(LIMIT_NS);
    private volatile boolean finished;

    RegionWatchdog(Scheduler scheduler) {
        super("ruby region watchdog");
        this.scheduler = scheduler;
        setDaemon(true);
        setPriority(Thread.MIN_PRIORITY);
    }

    void finish() {
        finished = true;
        LockSupport.unpark(this);
    }

    @Override
    public void run() {
        LOG.info("[free] region watchdog: a region tick that runs longer than {} ms is logged once with its stack (-Druby.free.stallMs, 0 = off)", LIMIT_NS / 1_000_000L);
        while (!finished) {
            LockSupport.parkNanos(this, stall.period());
            if (finished) break;
            long now = System.nanoTime();
            for (RegionThread t : scheduler.watched()) {
                try {
                    Stall.Verdict v = stall.check(t.watch, now);
                    if (v == Stall.Verdict.STALLED) report(t, now);
                    else if (v == Stall.Verdict.ENDED) LOG.warn("[free] watchdog: the stalled tick of {} on {} ended after about {} s", t.watch.reportedWhat(), t.getName(),
                        String.format(java.util.Locale.ROOT, "%.1f", t.watch.endedAfter() / 1e9));
                } catch (Throwable e) {
                    // The monitor must keep running; a report that failed is logged as such.
                    LOG.error("[free] watchdog: could not report {}", t.getName(), e);
                }
            }
        }
    }

    private void report(RegionThread t, long now) {
        Object what = t.watch.reportedWhat();
        long began = t.watch.reportedBegan();
        StringBuilder b = new StringBuilder(4096);
        b.append(String.format(java.util.Locale.ROOT, "[free] watchdog: %s has been in one region tick for %.1f s (limit %d ms) on %s",
            what instanceof RegionData d ? region(d) : String.valueOf(what), (now - began) / 1e9, LIMIT_NS / 1_000_000L, t.getName()));
        if (what instanceof RegionData d) {
            b.append("; phase ").append(phaseOf(d));
            Object at = atOf(d);
            if (at != null) b.append(", on ").append(describe(at));
        }
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        ThreadInfo info = mx.getThreadInfo(new long[] {t.getId()}, mx.isObjectMonitorUsageSupported(), mx.isSynchronizerUsageSupported())[0];
        // The gate: its lock is only ever held for short checks. If this thread is blocked on it, the holder is named instead of
        // waiting for the lock here (a holder that never lets go must not stop the monitor too).
        LockInfo lock = info == null ? null : info.getLockInfo();
        if (info != null && info.getThreadState() == Thread.State.BLOCKED && lock != null && lock.getIdentityHashCode() == System.identityHashCode(t.gate)) {
            b.append("\n  gate: blocked on the gate's lock, held by ").append(info.getLockOwnerName());
        } else {
            b.append("\n  gate: ").append(t.gate.describe(t.ctx));
        }
        b.append("\n  stack of ").append(t.getName());
        if (info == null) {
            b.append(": thread ended");
        } else {
            b.append(" (").append(info.getThreadState());
            if (lock != null) b.append(" on ").append(lock);
            if (info.getLockOwnerName() != null) b.append(" owned by ").append(info.getLockOwnerName());
            b.append("):");
            StackTraceElement[] st = info.getStackTrace();
            MonitorInfo[] monitors = info.getLockedMonitors();
            for (int i = 0; i < st.length && i < FRAMES; i++) {
                b.append("\n\tat ").append(st[i]);
                for (MonitorInfo m : monitors) if (m.getLockedStackDepth() == i) b.append("\n\t- locked ").append(m);
            }
            if (st.length > FRAMES) b.append("\n\t... ").append(st.length - FRAMES).append(" more frames (-Druby.free.stallFrames)");
            for (LockInfo s : info.getLockedSynchronizers()) b.append("\n\t- holds ").append(s);
        }
        LOG.error(b.toString());
    }

    /** Region id, level, number of sections and the block bounds of its land. Land changes only in the window, which waits for this tick. */
    static String region(RegionData d) {
        StringBuilder b = new StringBuilder();
        b.append(d.region).append(" of ").append(d.fl.level.dimension().identifier());
        try {
            int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE, n = 0;
            for (long s : d.region.sections()) {
                int x = Land.sx(s), z = Land.sz(s);
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minZ = Math.min(minZ, z);
                maxZ = Math.max(maxZ, z);
                n++;
            }
            if (n > 0) b.append(String.format(java.util.Locale.ROOT, " (%d sections, blocks x %d..%d, z %d..%d)", n, minX * 64, maxX * 64 + 63, minZ * 64, maxZ * 64 + 63));
            else b.append(" (no land)");
        } catch (RuntimeException e) {
            b.append(" (land not readable now)");
        }
        return b.toString();
    }

    /**
     * What a region tick was on; read while the stalled thread may still change it, so any failure gives a short text. 
     * this runs on the Server thread while it waits, so it calls no method a mod can override (toString, a mod's own ticker): a mod
     * method may take a lock the stalled region holds, and the Server thread would then wait for it too. Only the class, the identity and
     * vanilla's own final methods.
     */
    static String describe(Object at) {
        try {
            if (at instanceof TickingBlockEntity t) {
                String k = t.getClass().getName();
                return "block entity ticker " + k + "@" + Integer.toHexString(System.identityHashCode(t))
                    + (k.startsWith("net.minecraft.") ? " at " + t.getPos() : "");
            }
            if (at instanceof net.minecraft.world.level.ChunkPos p) return "chunk " + p + " (blocks " + p.getMinBlockX() + ", " + p.getMinBlockZ() + ")";
            if (at instanceof net.minecraft.world.entity.Entity e) return "entity " + e.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(e))
                + " near " + e.blockPosition();
            if (at instanceof net.minecraft.world.level.BlockEventData e) return "block event " + e;
            return String.valueOf(at);
        } catch (Throwable e) {
            return at.getClass().getName() + " (not readable now: " + e + ")";
        }
    }
}
