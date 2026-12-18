package rustcore.free;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/** Stands in Level.random: a region tick draws from the region's own numbers, everybody else from the level's original source. */
final class RegionRandom implements RandomSource, rustcore.ordered.HashedRandom {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    final RandomSource before;
    final Level level;
    /** True while the level has a single region, which shares the level's sequence with the window. */
    volatile boolean sole;
    private final RandomSource side = RandomSource.createThreadSafe();
    /** True when the level's original random is C2ME's thread-checked CheckedThreadLocalRandom. */
    private final boolean checked;

    /** Vanilla copy of the level's RNG state used while regions are active, keeping vanilla draw order
     * without triggering thread-owner checks on {@link #before}; written back on {@link #giveBack}. */
    private volatile RandomSource own;
    private boolean unknown;
    private volatile boolean given;

    RegionRandom(RandomSource before, Level level) {
        this.before = before;
        this.level = level;
        this.checked = before.getClass().getName().endsWith(".CheckedThreadLocalRandom");
    }

    /** Server thread in window (all regions held): copies the level's RNG state into {@link #own}. */
    void takeOver() {
        if (own != null || unknown) return;
        RandomSource c = RandomState.copy(before);
        if (c == null) {
            unknown = true;
            LOG.warn("[free] level random of {} is a {}: its state cannot be copied, so with one region that region draws it on its own thread", level.dimension().identifier(), before.getClass().getName());
            return;
        }
        if (CHECK && !check()) {
            unknown = true;
            return;
        }
        own = c;
    }

    private static final boolean CHECK = Boolean.getBoolean(rustcore.RubyProperties.key("ruby.free.randomCheck"));

    private boolean check() {
        RandomSource keep = RandomState.copy(before), probe = RandomState.copy(before);
        int bad = -1;
        boolean back = false;
        try {
        for (int i = 0; i < 256 && bad < 0; i++) {
            boolean same = switch (i % 8) {
                case 0 -> probe.nextInt() == before.nextInt();
                case 1 -> probe.nextInt(1000 + i) == before.nextInt(1000 + i);
                case 2 -> probe.nextLong() == before.nextLong();
                case 3 -> probe.nextBoolean() == before.nextBoolean();
                case 4 -> Float.floatToRawIntBits(probe.nextFloat()) == Float.floatToRawIntBits(before.nextFloat());
                case 5 -> Double.doubleToRawLongBits(probe.nextDouble()) == Double.doubleToRawLongBits(before.nextDouble());
                case 6 -> Double.doubleToRawLongBits(probe.nextGaussian()) == Double.doubleToRawLongBits(before.nextGaussian());
                default -> probe.nextIntBetweenInclusive(-5, 5 + i) == before.nextIntBetweenInclusive(-5, 5 + i);
            };
            if (!same) bad = i;
        }
        } finally {
            back = RandomState.write(keep, before);
        }
        RandomSource again = RandomState.copy(before);
        boolean restored = back && again.nextLong() == keep.nextLong() && RandomState.seed(again) == RandomState.seed(keep);
        LOG.info("[free] random check {}: {} ({}), state written back {}", level.dimension().identifier(), bad < 0 ? "PASS, 256 draws of the copy equal the level's own" : "FAIL at draw " + bad + "; the copy is not used", before.getClass().getName(), restored);
        return bad < 0 && restored;
    }

    /** Server thread with regions stopped: writes {@link #own} back into {@link #before}. */
    void giveBack() {
        given = true;
        RandomSource o = own;
        if (o == null) return;
        RandomState.write(o, before);
        own = null;
    }

    /** Reads the level's current seed without drawing from the sequence. */
    long levelSeed() {
        RandomSource o = own;
        return RandomState.seed(o != null ? o : before);
    }

    @Override
    public RandomSource hashed() {
        RandomSource o = own;
        return o != null ? o : before;
    }

    private RandomSource now() {
        if (given) return before;
        RandomSource o = own;
        RegionData d = RegionData.current();
        if (d != null && d.fl.level == level) {
            // Concurrent cells each use their own cell-local random.
            if (Thread.currentThread() instanceof RegionThread t) {
                rustcore.region.Region c = t.cell();
                if (c != null) return c.random();
            }
            if (!sole) return d.random;
            if (o != null) return o;
            // Sole region is the only user of before during this unit; mark it borrowed for C2ME's thread check.
            if (checked && Thread.currentThread() instanceof RegionThread t) t.borrowedRandom = before;
            return before;
        }
        if (d != null && Lockstep.on() && Thread.currentThread() instanceof RegionThread t && alone(t, d)) {
            // Lockstep cross-level draw while alone on this thread preserves vanilla draw order.
            if (o != null) return o;
            if (!checked && RandomState.known(before)) return before;
        }
        if (o != null) {
            // Outside region ticks, only the Server thread draws own (and only in window when sole).
            Global g = Global.current();
            if (g == null || Thread.currentThread() != g.thread) return side;
            return !sole || g.windowOpen ? o : side;
        }
        // Off-level region threads and the startup probe draw from side instead of sharing before.
        if (!sole) return Probe.regionLike() ? side : before;
        Global g = Global.current();
        return g != null && g.windowOpen && Thread.currentThread() == g.thread ? before : side;
    }

    /** Lockstep: true if this region thread is the only active worker in its level. */
    private static boolean alone(RegionThread t, RegionData d) {
        if (t.inCell()) return false;
        if (d.fl.random.sole) return true;
        Ctx c = t.gateCtx();
        return c.inUnit && t.gate.holdsStop(c);
    }

    @Override
    public RandomSource fork() {
        return now().fork();
    }

    @Override
    public PositionalRandomFactory forkPositional() {
        return now().forkPositional();
    }

    @Override
    public void setSeed(long seed) {
        now().setSeed(seed);
    }

    @Override
    public int nextInt() {
        return now().nextInt();
    }

    @Override
    public int nextInt(int bound) {
        return now().nextInt(bound);
    }

    @Override
    public int nextInt(int origin, int bound) {
        return now().nextInt(origin, bound);
    }

    @Override
    public int nextIntBetweenInclusive(int min, int max) {
        return now().nextIntBetweenInclusive(min, max);
    }

    @Override
    public long nextLong() {
        return now().nextLong();
    }

    @Override
    public boolean nextBoolean() {
        return now().nextBoolean();
    }

    @Override
    public float nextFloat() {
        return now().nextFloat();
    }

    @Override
    public double nextDouble() {
        return now().nextDouble();
    }

    @Override
    public double nextGaussian() {
        return now().nextGaussian();
    }

    @Override
    public double triangle(double mean, double spread) {
        return now().triangle(mean, spread);
    }

    @Override
    public void consumeCount(int count) {
        now().consumeCount(count);
    }
}
