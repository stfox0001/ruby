package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/**
 * the thread of start-up check 4 ("Server region probe", rustcore.scan.ScanAtStart.probe) while it
 * runs. It stands in for a region thread, so Level.random routes it as one (RegionRandom.now): it draws the side source, never the
 * level's original one, which a source that checks the drawing thread (uwrad's or C2ME's CheckedThreadLocalRandom) gives only to the
 * Server thread. A real region thread never draws the original either, so check 4 tests what the regions will do.
 * <p>
 * a level's random is a RegionRandom only while free regions may still start (the passthrough of
 * FreeLevel, or the regions themselves). Once a static check refused them, the levels have their original sources back
 * (FreeLevel.noPassthrough), and check 4 still runs on them: Immersive Melodies 0.8.6 then drew the original from the probe thread
 * (ServerWorldMixin.onAddEntity, EntityEquiper.shouldEquip, level.getRandom().nextFloat()) and uwrad strict refused it, so check 4 failed
 * although region threads would never draw that source. {@link #cover} puts, for the length of the probe, a router into Level.random of
 * every level that has no RegionRandom: the probe thread draws a source of its own, every other thread the original, in the original
 * order. {@link #uncover} takes it out again.
 */
public final class Probe {
    private static volatile Thread thread;
    /** check4-c2me: C2ME's entity check on the probe thread gets true once, as on a region thread (Threads.armSameThreadOnce). Probe thread only. */
    static boolean sameThreadOnce;
    /** How often C2ME's check was answered so for the probe thread, for the log of check 4. */
    static int c2mePassed;

    private Probe() {
    }

    /** The probe thread, before it starts. */
    public static void start(Thread t) {
        sameThreadOnce = false;
        c2mePassed = 0;
        thread = t;
    }

    /** check4-c2me: how often C2ME's entity check let the last probe thread through as a region thread (0 without C2ME). */
    public static int c2mePassed() {
        return c2mePassed;
    }

    /** the probe thread never started (an exception before t.start()). */
    public static void cancel(Thread t) {
        if (thread == t) thread = null;
    }

    /** The probe thread itself, in its finally: from here on it is an ordinary thread again. */
    public static void end() {
        if (thread == Thread.currentThread()) {
            sameThreadOnce = false;
            thread = null;
        }
    }

    /** defaults-perf (work 9 addendum): whether t is the probe thread of start-up check 4 while it runs. */
    public static boolean isProbe(Thread t) {
        return t == thread;
    }

    /** True on a thread that draws like a region thread: a region thread, or the probe while it runs. */
    static boolean regionLike() {
        Thread c = Thread.currentThread();
        return c instanceof RegionThread || c == thread;
    }

    /**
     * Item 15, Server thread, before the probe thread starts: every level whose random is not a RegionRandom gets a router for the probe.
     * Returns what {@link #uncover} needs to put the originals back.
     */
    public static List<Object> cover(MinecraftServer server) {
        List<Object> covered = new ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            if (level.random instanceof RegionRandom || level.random instanceof Router) continue;
            // with -Druby.regions=off the free mixins are not applied (Plugin leaves out .mixin.free.), so the level
            // has no setter. No region can start there, so the probe draws the level's own source, as before item 15.
            if (!(level instanceof rustcore.mixin.free.FreeLevelAccess)) continue;
            Router r = new Router(level.random);
            ((rustcore.mixin.free.FreeLevelAccess) level).rustcore$setRandom(r);
            covered.add(level);
            covered.add(r);
        }
        return covered;
    }

    /** Item 15, Server thread, after the probe: each router that is still in its level's field gives the field its original back. */
    public static int uncover(List<Object> covered) {
        int n = 0;
        for (int i = 0; i + 1 < covered.size(); i += 2) {
            ServerLevel level = (ServerLevel) covered.get(i);
            Router r = (Router) covered.get(i + 1);
            if (level.random != r) continue;
            ((rustcore.mixin.free.FreeLevelAccess) level).rustcore$setRandom(r.before);
            n++;
        }
        return n;
    }

    /** Item 15: Level.random during the probe: the probe thread draws its own numbers, every other thread the level's original source. */
    static final class Router implements RandomSource {
        final RandomSource before;
        private final RandomSource side = RandomSource.createThreadSafe();

        Router(RandomSource before) {
            this.before = before;
        }

        private RandomSource now() {
            return Thread.currentThread() == thread ? side : before;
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
}
