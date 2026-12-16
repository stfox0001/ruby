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

/**
 * Item 11: the state of a vanilla random source (the 48-bit seed and the cached gaussian), read and written without a draw. A copy is a
 * plain vanilla source of the same kind that continues the original's sequence number for number; a subclass that only checks the drawing
 * thread (uwrad's or C2ME's CheckedThreadLocalRandom, both SingleThreadedRandomSource) is copied as a plain SingleThreadedRandomSource, so
 * the copy never runs the check. A source of any other kind has no copy (null).
 */
@SuppressWarnings("deprecation")
final class RandomState {
    private RandomState() {
    }

    /** A vanilla source in the state of {@code src}, or null if its kind is not known. Does not draw from {@code src}. */
    static RandomSource copy(RandomSource src) {
        // only the vanilla classes themselves, and the subclasses known to add nothing but a check of the drawing thread.
        // Any other subclass may change the numbers (an override of next), which a plain copy would drop: it gets no copy.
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

    /** The kinds {@link #copy} may stand in for. */
    static boolean known(RandomSource src) {
        Class<?> k = src.getClass();
        if (k == SingleThreadedRandomSource.class || k == ThreadSafeLegacyRandomSource.class || k == LegacyRandomSource.class) return true;
        // uwrad's and C2ME's CheckedThreadLocalRandom: a SingleThreadedRandomSource whose next only checks the thread, then draws as its super.
        return src instanceof SingleThreadedRandomSource && k.getName().endsWith(".CheckedThreadLocalRandom");
    }

    /** Puts the state of {@code from} (a copy made by {@link #copy}) into {@code to}; false if {@code to} is of no known kind. */
    static boolean write(RandomSource from, RandomSource to) {
        long seed = seed(from);
        if (to instanceof SingleThreadedRandomSource s) ((RandomSeedAccess) s).rustcore$setSeed(seed);
        else if (to instanceof ThreadSafeLegacyRandomSource s) ((SafeLegacySeedAccess) s).rustcore$seed().set(seed);
        else if (to instanceof LegacyRandomSource s) ((LegacySeedAccess) s).rustcore$seed().set(seed);
        else return false;
        gauss(gaussian(from), gaussian(to));
        return true;
    }

    /** The 48-bit seed of a source of a known kind (0 otherwise), read without a draw. */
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

    /**
     * The seed of one region's own numbers for the coming ticks, when a level has more than one region: from the level's sequence as it
     * stands (read, not drawn), the server tick and the region's id, mixed (SplitMix64's finaliser), so the same world and the same moves
     * give the same numbers in every region, and the level's own sequence is not used up.
     */
    static long regionSeed(long levelSeed, long tick, int region) {
        long z = levelSeed * 0x9E3779B97F4A7C15L + tick * 0xBF58476D1CE4E5B9L + (region + 1L) * 0x94D049BB133111EBL;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
