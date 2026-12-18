package rustcore.free;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraft.world.level.levelgen.ThreadSafeLegacyRandomSource;
import rustcore.mixin.free.GaussianAccess;
import rustcore.mixin.free.LegacySeedAccess;
import rustcore.mixin.free.RandomSeedAccess;
import rustcore.mixin.free.SafeLegacySeedAccess;

/** Reads and copies vanilla RandomSource state (48-bit seed + cached gaussian) without drawing.
 * Only exact vanilla classes and thread-checking subclasses are copied; custom overrides return null. */
@SuppressWarnings("deprecation")
final class RandomState {
    private RandomState() {
    }

    /** Copies a known vanilla RandomSource without advancing it, or returns null for unknown subclasses. */
    static RandomSource copy(RandomSource src) {
        if (!known(src)) return null;
        RandomSource c;
        if (src instanceof SingleThreadedRandomSource s) {
            c = new SingleThreadedRandomSource(0L);
            ((RandomSeedAccess) c).rustcore$setSeed(((RandomSeedAccess) s).rustcore$seed());
        } else if (src instanceof ThreadSafeLegacyRandomSource s) {
            c = new ThreadSafeLegacyRandomSource(0L);
            ((SafeLegacySeedAccess) c).rustcore$seed().set(((SafeLegacySeedAccess) s).rustcore$seed().get());
        } else if (src instanceof LegacyRandomSource s) {
            c = new LegacyRandomSource(0L);
            ((LegacySeedAccess) c).rustcore$seed().set(((LegacySeedAccess) s).rustcore$seed().get());
        } else {
            return null;
        }
        gauss(gaussian(src), gaussian(c));
        return c;
    }

    static boolean known(RandomSource src) {
        Class<?> k = src.getClass();
        if (k == SingleThreadedRandomSource.class || k == ThreadSafeLegacyRandomSource.class || k == LegacyRandomSource.class) return true;
        return src instanceof SingleThreadedRandomSource && k.getName().endsWith(".CheckedThreadLocalRandom");
    }

    /** Writes seed and gaussian state from a copy back into a known RandomSource. */
    static boolean write(RandomSource from, RandomSource to) {
        long seed = seed(from);
        if (to instanceof SingleThreadedRandomSource s) ((RandomSeedAccess) s).rustcore$setSeed(seed);
        else if (to instanceof ThreadSafeLegacyRandomSource s) ((SafeLegacySeedAccess) s).rustcore$seed().set(seed);
        else if (to instanceof LegacyRandomSource s) ((LegacySeedAccess) s).rustcore$seed().set(seed);
        else return false;
        gauss(gaussian(from), gaussian(to));
        return true;
    }

    static long seed(RandomSource s) {
        if (s instanceof SingleThreadedRandomSource r) return ((RandomSeedAccess) r).rustcore$seed();
        if (s instanceof ThreadSafeLegacyRandomSource r) return ((SafeLegacySeedAccess) r).rustcore$seed().get();
        if (s instanceof LegacyRandomSource r) return ((LegacySeedAccess) r).rustcore$seed().get();
        return 0L;
    }

    private static MarsagliaPolarGaussian gaussian(RandomSource s) {
        if (s instanceof SingleThreadedRandomSource r) return ((RandomSeedAccess) r).rustcore$gaussian();
        if (s instanceof ThreadSafeLegacyRandomSource r) return ((SafeLegacySeedAccess) r).rustcore$gaussian();
        if (s instanceof LegacyRandomSource r) return ((LegacySeedAccess) r).rustcore$gaussian();
        return null;
    }

    private static void gauss(MarsagliaPolarGaussian from, MarsagliaPolarGaussian to) {
        if (from == null || to == null) return;
        GaussianAccess f = (GaussianAccess) from, t = (GaussianAccess) to;
        t.rustcore$setNext(f.rustcore$next());
        t.rustcore$setHave(f.rustcore$have());
    }

    /** Mixes level seed, tick, and region id via SplitMix64 so multi-region seeds are deterministic without drawing from the level RNG. */
    static long regionSeed(long levelSeed, long tick, int region) {
        long z = levelSeed * 0x9E3779B97F4A7C15L + tick * 0xBF58476D1CE4E5B9L + (region + 1L) * 0x94D049BB133111EBL;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
