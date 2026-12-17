package rustcore.mixin.free;

import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Part 1e: region threads read the ticking levels (shouldTickBlocksAt, inEntityTickingRange) while the chunk part changes them. */
@Mixin(SimulationChunkTracker.class)
public interface TickingAccess {
    @Accessor("chunks")
    Long2ByteMap rustcore$chunks();

    @Mutable
    @Accessor("chunks")
    void rustcore$setChunks(Long2ByteMap map);
}
