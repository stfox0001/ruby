package rustcore.mixin.free;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Level.class)
public interface FreeLevelAccess {
    @Mutable
    @Accessor("random")
    void rustcore$setRandom(RandomSource random);

    @Accessor("neighborUpdater")
    CollectingNeighborUpdater rustcore$neighbors();

    @Mutable
    @Accessor("neighborUpdater")
    void rustcore$setNeighbors(CollectingNeighborUpdater updater);

    /** The late install of free regions (rustcore.free.LateStart) moves the tickers into the regions. */
    @Accessor("blockEntityTickers")
    java.util.List<net.minecraft.world.level.block.entity.TickingBlockEntity> rustcore$tickers();

    @Accessor("pendingBlockEntityTickers")
    java.util.List<net.minecraft.world.level.block.entity.TickingBlockEntity> rustcore$pendingTickers();
}
