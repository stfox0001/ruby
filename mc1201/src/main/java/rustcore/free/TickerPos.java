package rustcore.free;

import net.minecraft.core.BlockPos;

/**
 * Added to LevelChunk.RebindableTickingBlockEntityWrapper in free mode (rustcore.mixin.free.TickerPosMixin): the position of its block
 * entity, kept while the wrapper is rebound. Canary, Radium and Lithium put a sleeping block entity to sleep by rebinding its wrapper to
 * a ticker whose getPos() is null; the regions still need the position to route and move the wrapper.
 */
public interface TickerPos {
    BlockPos rustcore$pos();
}
