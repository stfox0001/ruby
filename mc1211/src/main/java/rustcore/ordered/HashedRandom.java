package rustcore.ordered;

import net.minecraft.util.RandomSource;

/**
 * A level random that stands in for the level's own source (rustcore.free.RegionRandom): the lockstep hash (WorldHash) reads the source
 * that holds the level's sequence now, so runs with and without free regions hash the same numbers.
 */
public interface HashedRandom {
    RandomSource hashed();
}
