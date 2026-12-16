package rustcore.region;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/** Stands in Level.random: a region draws from its own numbers, everybody else from what was there before. The original throws when two threads meet. */
final class RegionRandom implements RandomSource {
    final RandomSource before;

    RegionRandom(RandomSource before) {
        this.before = before;
    }

    private RandomSource now() {
        Region r = Phase.region();
        return r == null ? before : r.random;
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
}
