package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/** Isolates the startup probe thread's RNG draws from server-thread-only level RandomSources.
 * Temporarily wraps non-RegionRandom levels while the probe runs and restores them afterward. */
public final class Probe {
    private static volatile Thread thread;
    /** Probe thread only: allows one C2ME same-thread entity check to pass as a region thread. */
    static boolean sameThreadOnce;
    static int c2mePassed;

    private Probe() {
    }

    public static void start(Thread t) {
        sameThreadOnce = false;
        c2mePassed = 0;
        thread = t;
    }

    public static int c2mePassed() {
        return c2mePassed;
    }

    public static void cancel(Thread t) {
        if (thread == t) thread = null;
    }

    public static void end() {
        if (thread == Thread.currentThread()) {
            sameThreadOnce = false;
            thread = null;
        }
    }

    public static boolean isProbe(Thread t) {
        return t == thread;
    }

    static boolean regionLike() {
        Thread c = Thread.currentThread();
        return c instanceof RegionThread || c == thread;
    }

    /** Server thread, before probe start: wraps non-RegionRandom levels so the probe draws from its own RNG. */
    public static List<Object> cover(MinecraftServer server) {
        List<Object> covered = new ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            if (level.random instanceof RegionRandom || level.random instanceof Router) continue;
            if (!(level instanceof rustcore.mixin.free.FreeLevelAccess)) continue;
            Router r = new Router(level.random);
            ((rustcore.mixin.free.FreeLevelAccess) level).rustcore$setRandom(r);
            covered.add(level);
            covered.add(r);
        }
        return covered;
    }

    /** Server thread, after probe end: restores original RandomSource fields installed by {@link #cover}. */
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
