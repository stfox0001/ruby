package rustcore.free;

/** Shared game time and per-region clocks. Shared time advances +1 per window after catching up
 * with the furthest region; each region keeps a private non-jumping tick clock for scheduled ticks. */
public final class Clock {
    /** Jump threshold for region tick count when behind Server; preserves parity. */
    public static final int COUNT_JUMP = 240;

    /** Shared game time; written only by the Server thread in the window. */
    private volatile long global;
    private volatile int globalTicks;
    private final java.util.concurrent.atomic.AtomicLong jumped = new java.util.concurrent.atomic.AtomicLong();
    private volatile long jumpedAtSync;

    /** Per-region clock state; accessed only by the region's ticking thread or Server while holding it. */
    public static final class Own {
        long tickTime;
        volatile long shown;
        long seen;
        int count;
        long sub;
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

    public long global() {
        return global + jumped.get() - jumpedAtSync;
    }

    public int globalTicks() {
        return globalTicks;
    }

    public void sync(long gameTime, int tickCount) {
        jumpedAtSync = jumped.get();
        global = gameTime;
        globalTicks = tickCount;
    }

    public Own fresh() {
        Own o = new Own(global, global, globalTicks);
        o.jumps = jumpedAtSync;
        return o;
    }

    /** Advances shared time in the window (regions stopped): catch up to furthestShown, then +1. */
    public void window(long furthestShown) {
        long base = global();
        jumpedAtSync = jumped.get();
        global = Math.max(base, furthestShown) + 1;
        globalTicks++;
    }

    /** Records an external game-time jump so all region clocks shift by the same delta. */
    public void jump(long delta) {
        if (delta != 0) jumped.addAndGet(delta);
    }

    public boolean everJumped() {
        return jumped.get() != 0 || jumpedAtSync != 0;
    }

    /** Applies pending time jumps to this Own; called by its ticking thread or Server while holding it. */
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

    private long globalFor(long jumps) {
        return global + jumps - jumpedAtSync;
    }

    /** Spreads each region's visible game time across the shared ticks it missed while keeping it strictly increasing.
     * At full speed this is exactly +1; a fixed lag would bias modulus-based logic at lower tick rates. */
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

    /** Advances tick count while game is frozen, leaving tickTime unchanged so scheduled ticks stay paused. */
    public void hold(Own o) {
        follow(o);
        long g = globalFor(o.jumps);
        if (g > o.shown) o.shown = g;
        o.seen = g;
        o.count++;
        if (globalTicks - o.count >= COUNT_JUMP) o.count += COUNT_JUMP;
    }

    /** On merge, keeps the greater shown/seen/count so the victim's area never goes backward. */
    public static void join(Own survivor, Own victim) {
        if (victim.shown > survivor.shown) survivor.shown = victim.shown;
        if (victim.seen > survivor.seen) survivor.seen = victim.seen;
        if (victim.count > survivor.count) survivor.count = victim.count;
    }

    /** Translates a caller-computed trigger onto the owner's private tick clock, preserving delay. */
    public static long schedule(long visibleToCaller, long trigger, Own owner) {
        return owner.tickTime + (trigger - visibleToCaller);
    }

    public static long nextSub(Own owner) {
        return owner.sub++;
    }

    public static long save(long trigger, Own owner) {
        return trigger - owner.tickTime;
    }

    public static long unpack(long delay, Own owner) {
        return owner.tickTime + delay;
    }

    public static long shift(long trigger, Own from, Own to) {
        return trigger - from.tickTime + to.tickTime;
    }
}
