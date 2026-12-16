package rustcore.free;

/**
 * Plan section 7. Game time is shared: it goes +1 per window, after catching up with the furthest region. Each region shows its own
 * value of it, which always rises and stays close to the shared one. Scheduled ticks use a private clock per region that never jumps,
 * except with the game time itself when something sets it ({@link #jump}).
 */
public final class Clock {
    /** After this many ticks behind the Server thread's count, a region's tick count jumps by the same amount, which keeps its parity. */
    public static final int COUNT_JUMP = 240;

    /** Shared game time; written only by the Server thread in the window. */
    private volatile long global;
    /** The Server thread's own tick count. */
    private volatile int globalTicks;
    /**
     * Sum of all jumps of the game time (setGameTime other than the level's own +1, see {@link #jump}), by any thread. Each Own follows
     * it ({@link #follow}) as the original's single clock would: shown time, seen time and tick clock move by the same amount.
     */
    private final java.util.concurrent.atomic.AtomicLong jumped = new java.util.concurrent.atomic.AtomicLong();
    /** {@link #jumped} when {@link #global} was last set ({@link #sync}, {@link #window}): global already holds the jumps up to here. */
    private volatile long jumpedAtSync;

    /** The clocks of one region. Used only by the thread that runs the region's tick, or by the Server thread while it holds the region. */
    public static final class Own {
        /** Private clock of scheduled ticks: +1 per own tick, never jumps. */
        long tickTime;
        /** Game time this region shows. */
        volatile long shown;
        /** The shared time at its last tick. */
        long seen;
        /** Tick count this region shows (MinecraftServer.getTickCount). */
        int count;
        /** Order of scheduled ticks with the same trigger. */
        long sub;
        /** The part of {@link Clock#jumped} this Own already moved by. */
        long jumps;

        public Own(long tickTime, long shown, int count) {
            this.tickTime = tickTime;
            this.shown = shown;
            this.seen = shown;
            this.count = count;
        }

        public Own copy() {
            Own o = new Own(tickTime, shown, count);
            o.seen = seen;
            o.sub = sub;
            o.jumps = jumps;
            return o;
        }

        public long tickTime() {
            return tickTime;
        }

        public long shown() {
            return shown;
        }

        public int count() {
            return count;
        }
    }

    public Clock(long gameTime, int tickCount) {
        global = gameTime;
        globalTicks = tickCount;
    }

    /** The shared time, with the jumps made since it was last set (a jump between windows shows at once, as in the original). */
    public long global() {
        return global + jumped.get() - jumpedAtSync;
    }

    public int globalTicks() {
        return globalTicks;
    }

    /** In mode turn the shared time is the game's own: read at the start of each region phase, before any region ticks. */
    public void sync(long gameTime, int tickCount) {
        jumpedAtSync = jumped.get();
        global = gameTime;
        globalTicks = tickCount;
    }

    /** A fresh region starts on the shared clock. */
    public Own fresh() {
        Own o = new Own(global, global, globalTicks);
        o.jumps = jumpedAtSync;
        return o;
    }

    /** In the window, with all regions stopped: catch up with the furthest region, then +1. */
    public void window(long furthestShown) {
        long base = global();
        jumpedAtSync = jumped.get();
        global = Math.max(base, furthestShown) + 1;
        globalTicks++;
    }

    /**
     * Something set the game time to another value than the level's own +1 per tick (a mod, a test tool): it moved by delta. As with the
     * original's one clock, every region's shown time, seen time and tick clock move by the same delta, forward or back, each when it
     * {@link #follow}s; scheduled ticks and torch toggles keep their triggers on the tick clock, so they come due as the original's would.
     */
    public void jump(long delta) {
        if (delta != 0) jumped.addAndGet(delta);
    }

    /** Whether the game time ever jumped on this clock (otherwise there is nothing to follow). */
    public boolean everJumped() {
        return jumped.get() != 0 || jumpedAtSync != 0;
    }

    /**
     * Moves this Own by the jumps it has not followed yet. Called only by whoever may touch it: its ticking thread (start of its tick, or
     * the thread that made the jump inside the tick) or the Server thread while it holds the region (before land changes).
     */
    public void follow(Own o) {
        long j = jumped.get();
        if (j == o.jumps) return;
        synchronized (o) {
            long d = j - o.jumps;
            if (d == 0) return;
            o.jumps = j;
            o.tickTime += d;
            o.seen += d;
            o.shown += d;
        }
    }

    /** The shared time as an Own that followed exactly {@code jumps} sees it (one consistent read even while another thread jumps). */
    private long globalFor(long jumps) {
        return global + jumps - jumpedAtSync;
    }

    /**
     * At the start of a region's tick. u is an evenly spread number in [0, 1); s is how far the shared time moved since the region's
     * last tick. The region shows the shared time minus floor(u * s), but never less than its last value + 1.
     *
     * <p>Changed against the plan, which said "at most 2 behind: +1". The model test showed that this rule makes "% 20 == 0" hit 1/30 or
     * 1/15 of the ticks of a region at 10 TPS, depending on the parity of the shared time, because the region then alternates between 0
     * and 1 behind. Without it the values of consecutive ticks fall into consecutive windows (G - s, G], so they are spread evenly and
     * still always rise. At full speed (s = 1) it is still exactly +1 per tick.
     */
    public void tick(Own o, double u) {
        follow(o);
        long g = globalFor(o.jumps);
        long s = g - o.seen;
        long t = Math.max(o.shown + 1, g - (long) Math.floor(u * s));
        o.shown = t;
        o.seen = g;
        o.tickTime++;
        o.count++;
        if (globalTicks - o.count >= COUNT_JUMP) o.count += COUNT_JUMP;
    }

    /**
     * K1: a region tick while the game is frozen (Carpet's /tick freeze): game time and scheduled ticks stand still, as in the original,
     * where tickTime() and the scheduled ticks are skipped; the tick count still counts. The shown time only follows a shared time that
     * moved (a command sets the time while frozen), never back; tickTime is left alone, so no scheduled tick comes due meanwhile.
     */
    public void hold(Own o) {
        follow(o);
        long g = globalFor(o.jumps);
        if (g > o.shown) o.shown = g;
        o.seen = g;
        o.count++;
        if (globalTicks - o.count >= COUNT_JUMP) o.count += COUNT_JUMP;
    }

    /**
     * R18: at a merge where the shared time is not kept ahead of every region (mc1201 part 1e syncs it to the game's own time), the
     * survivor takes the later shown time, seen and tick count of the two, so the victim's area never sees them stand still or go back.
     * tickTime is left alone: scheduled ticks are shifted by it.
     */
    public static void join(Own survivor, Own victim) {
        if (victim.shown > survivor.shown) survivor.shown = victim.shown;
        if (victim.seen > survivor.seen) survivor.seen = victim.seen;
        if (victim.count > survivor.count) survivor.count = victim.count;
    }

    /**
     * Converts a trigger the caller computed from the time it sees into the owner's private clock, keeping the delay. This covers every
     * caller, including one that entered another region.
     */
    public static long schedule(long visibleToCaller, long trigger, Own owner) {
        return owner.tickTime + (trigger - visibleToCaller);
    }

    public static long nextSub(Own owner) {
        return owner.sub++;
    }

    /** Saving a chunk: the delay left, measured on the owner's clock. */
    public static long save(long trigger, Own owner) {
        return trigger - owner.tickTime;
    }

    /** Loading a chunk into a region. */
    public static long unpack(long delay, Own owner) {
        return owner.tickTime + delay;
    }

    /** Moving a scheduled tick from one region to another (merge, split, FOLD and unfold). */
    public static long shift(long trigger, Own from, Own to) {
        return trigger - from.tickTime + to.tickTime;
    }
}
