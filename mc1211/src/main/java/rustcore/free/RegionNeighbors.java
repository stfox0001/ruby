package rustcore.free;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.NeighborUpdater;

/**
 * Stands in Level.neighborUpdater: a region tick uses the region's own collecting updater (its stack and count), everybody else the
 * level's original one. Each updater is bound to its level, so a region of another level never lends its own.
 */
final class RegionNeighbors implements NeighborUpdater {
    final NeighborUpdater before;
    final Level level;

    RegionNeighbors(NeighborUpdater before, Level level) {
        this.before = before;
        this.level = level;
    }

    private NeighborUpdater now() {
        RegionData d = RegionData.current();
        return d == null || d.fl.level != level ? before : d.neighbors;
    }

    @Override
    public void shapeUpdate(Direction direction, BlockState state, BlockPos pos, BlockPos from, int flags, int limit) {
        now().shapeUpdate(direction, state, pos, from, flags, limit);
    }

    @Override
    public void neighborChanged(BlockPos pos, Block block, BlockPos from) {
        now().neighborChanged(pos, block, from);
    }

    @Override
    public void neighborChanged(BlockState state, BlockPos pos, Block block, BlockPos from, boolean moved) {
        now().neighborChanged(state, pos, block, from, moved);
    }

    @Override
    public void updateNeighborsAtExceptFromFacing(BlockPos pos, Block block, Direction except) {
        now().updateNeighborsAtExceptFromFacing(pos, block, except);
    }
}
