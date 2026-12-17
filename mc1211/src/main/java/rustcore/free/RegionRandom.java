package rustcore.free;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/** Stands in Level.random: a region tick draws from the region's own numbers, everybody else from the level's original source. */
final class RegionRandom implements RandomSource, rustcore.ordered.HashedRandom {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    final RandomSource before;
    final Level level;
    /**
     * While the level has one region (set in the window, where regions change): that region draws from {@link #before}, the level's
     * own sequence, as the original level tick does; the window (Server thread) too. Everybody else outside the window draws from here,
     * so the original source never has two users at once.
     */
    volatile boolean sole;
    private final RandomSource side = RandomSource.createThreadSafe(); // drawn by any thread outside the regions' own sources
    /** C2ME2: the level's source is C2ME's CheckedThreadLocalRandom, which lets only Level.thread (the Server thread) draw. */
    private final boolean checked;

    /**
     * Item 11: from the first window on, the level's sequence lives here, in a plain vanilla source that continued {@link #before}
     * number for number (RandomState.copy); {@link #before} itself is drawn by nobody until {@link #giveBack} writes the state back. So
     * a source that checks the drawing thread (uwrad, C2ME) never sees a region thread, and the level's sequence keeps its vanilla order:
     * the window (Server thread) and, with one region, that region draw it in turn, as the original level tick does. Null before the
     * first window, after the stop, and for a source of unknown kind (then the routing below without it, as before item 11).
     */
    private volatile RandomSource own;
    private boolean unknown;
    /** set by {@link #giveBack} at the stop, after which no region draws any more. */
    private volatile boolean given;

    RegionRandom(RandomSource before, Level level) {
        this.before = before;
        this.level = level;
        this.checked = before.getClass().getName().endsWith(".CheckedThreadLocalRandom");
    }

    /** Item 11, Server thread, in the window (all regions held): the level's sequence moves to {@link #own}. Idempotent. */
    void takeOver() {
        if (own != null || unknown) return;
        RandomSource c = RandomState.copy(before);
        if (c == null) {
            unknown = true;
            LOG.warn("[free] level random of {} is a {}: its state cannot be copied, so with one region that region draws it on its own thread", level.dimension().identifier(), before.getClass().getName());
            return;
        }
        // a copy that drew other numbers than the level's own is not used.
        if (CHECK && !check()) {
            unknown = true;
            return;
        }
        own = c;
    }

    /** -Druby.free.randomCheck=true (test): at the take-over, a copy must draw what the level's own source draws. */
    private static final boolean CHECK = Boolean.getBoolean(rustcore.RubyProperties.key("ruby.free.randomCheck"));

    /**
     * Server thread (the owner of a checked source), in the window, before {@link #own} is set: a copy and {@link #before} draw the same
     * 256 numbers of every kind; then {@link #before} gets its state back from a second copy, so the level's sequence is not used up.
     */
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
            // the level's state goes back even if a draw threw.
            back = RandomState.write(keep, before);
        }
        RandomSource again = RandomState.copy(before);
        boolean restored = back && again.nextLong() == keep.nextLong() && RandomState.seed(again) == RandomState.seed(keep);
        LOG.info("[free] random check {}: {} ({}), state written back {}", level.dimension().identifier(), bad < 0 ? "PASS, 256 draws of the copy equal the level's own" : "FAIL at draw " + bad + "; the copy is not used", before.getClass().getName(), restored);
        return bad < 0 && restored;
    }

    /** Item 11, Server thread, regions stopped: the level's own source continues where the regions left the sequence. */
    void giveBack() {
        // from here on (all region threads have ended) the level's own source is drawn by everybody, as in the original;
        // before, a task run at stop on the Server thread (sole, window closed) drew the side source.
        given = true;
        RandomSource o = own;
        if (o == null) return;
        RandomState.write(o, before);
        own = null;
    }

    /** Item 11: the level's sequence as it stands, read without a draw (the seed of the regions' own numbers, RegionTick). */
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
            // Inside a cell (rustcore.region.FreeCells) each cell draws from its own numbers, seeded from the region's: cells of one
            // region run at the same time, so they never share the region's (or, with one region, the level's own) source.
            if (Thread.currentThread() instanceof RegionThread t) {
                rustcore.region.Region c = t.cell();
                if (c != null) return c.random();
            }
            if (!sole) return d.random;
            if (o != null) return o;
            // C2ME2: the sole region draws the level's own sequence and is its only user during a unit (the window and everybody else
            // draw elsewhere meanwhile), the same as the original level tick on the Server thread; C2ME's owner check is told so for
            // this source, on this thread, until the unit ends (Threads.borrowsRandom).
            if (checked && Thread.currentThread() instanceof RegionThread t) t.borrowedRandom = before;
            return before;
        }
        if (d != null && Lockstep.on() && Thread.currentThread() instanceof RegionThread t && alone(t, d)) {
            // Lockstep: a region of another level draws this level's random (a teleport across levels: the End platform's drops, the
            // portal search). Levels tick one after the other there, so this level's regions do not run now, and this thread is the only
            // one at work in its own level (a STOP, or its level's only region); the draw takes the level's own sequence at the point
            // the original reaches it (the overworld tick advances the End's random before the End ticks), as vanilla does.
            if (o != null) return o;
            if (!checked && RandomState.known(before)) return before;
        }
        if (o != null) {
            // Outside a region tick only the Server thread draws the level's sequence: always with several regions (they draw their
            // own), in the window with one (that region draws it meanwhile). Every other thread (another level's region, a chunk worker,
            // netty, the scan's probe) draws elsewhere, so the sequence has one user at a time and stays in the vanilla order.
            Global g = Global.current();
            if (g == null || Thread.currentThread() != g.thread) return side;
            return !sole || g.windowOpen ? o : side;
        }
        // A region thread of another level (or between ticks) never shares the level's own source with the Server thread; nor does
        // the probe of start-up check 4, which stands in for a region thread (item 13, Probe).
        if (!sole) return Probe.regionLike() ? side : before;
        Global g = Global.current();
        return g != null && g.windowOpen && Thread.currentThread() == g.thread ? before : side;
    }

    /** Lockstep: the region thread works alone in its level (its level has one region, or it holds the STOP in a unit). */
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
