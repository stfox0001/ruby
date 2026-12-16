package rustcore.free;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/**
 * Part 1e: a server-wide random source that several region threads draw from (the loot random sequences). Each draw holds the lock of
 * the source, so two threads never tear its state; the order of draws between regions is as unordered as the regions themselves.
 */
public final class LockedRandom implements RandomSource {
    private final RandomSource source;

    public LockedRandom(RandomSource source) {
        this.source = source;
    }

    @Override
    public RandomSource fork() {
        synchronized (source) {
            return source.fork();
        }
    }

    @Override
    public PositionalRandomFactory forkPositional() {
        synchronized (source) {
            return source.forkPositional();
        }
    }

    @Override
    public void setSeed(long seed) {
        synchronized (source) {
            source.setSeed(seed);
        }
    }

    @Override
    public int nextInt() {
        synchronized (source) {
            return source.nextInt();
        }
    }

    @Override
    public int nextInt(int bound) {
        synchronized (source) {
            return source.nextInt(bound);
        }
    }

    @Override
    public int nextIntBetweenInclusive(int min, int max) {
        synchronized (source) {
            return source.nextIntBetweenInclusive(min, max);
        }
    }

    @Override
    public int nextInt(int min, int max) {
        synchronized (source) {
            return source.nextInt(min, max);
        }
    }

    @Override
    public long nextLong() {
        synchronized (source) {
            return source.nextLong();
        }
    }

    @Override
    public boolean nextBoolean() {
        synchronized (source) {
            return source.nextBoolean();
        }
    }

    @Override
    public float nextFloat() {
        synchronized (source) {
            return source.nextFloat();
        }
    }

    @Override
    public double nextDouble() {
        synchronized (source) {
            return source.nextDouble();
        }
    }

    @Override
    public double nextGaussian() {
        synchronized (source) {
            return source.nextGaussian();
        }
    }

    @Override
    public double triangle(double mode, double deviation) {
        synchronized (source) {
            return source.triangle(mode, deviation);
        }
    }

    @Override
    public void consumeCount(int count) {
        synchronized (source) {
            source.consumeCount(count);
        }
    }
}
