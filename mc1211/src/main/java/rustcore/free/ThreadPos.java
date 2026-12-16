package rustcore.free;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * A MutableBlockPos whose coordinates belong to the thread that reads or writes them (each thread sees its own). For mutable positions
 * that a mod keeps once per level and that free mode's region threads would share, such as Lithium's alloc.chunk_random cache
 * (Optimod.randomPos). Every coordinate access of Vec3i, BlockPos and MutableBlockPos goes through getX/getY/getZ, get(Axis) and
 * setX/setY/setZ (checked with javap on 1.20.1), so those are the only ones replaced.
 */
final class ThreadPos extends BlockPos.MutableBlockPos {
    private final ThreadLocal<int[]> xyz = ThreadLocal.withInitial(() -> new int[3]);

    ThreadPos(BlockPos.MutableBlockPos from) {
        int[] a = xyz.get();
        a[0] = from.getX();
        a[1] = from.getY();
        a[2] = from.getZ();
    }

    @Override
    public int getX() {
        return xyz.get()[0];
    }

    @Override
    public int getY() {
        return xyz.get()[1];
    }

    @Override
    public int getZ() {
        return xyz.get()[2];
    }

    @Override
    public int get(Direction.Axis axis) {
        return axis.choose(getX(), getY(), getZ());
    }

    @Override
    public BlockPos.MutableBlockPos setX(int x) {
        xyz.get()[0] = x;
        return this;
    }

    @Override
    public BlockPos.MutableBlockPos setY(int y) {
        xyz.get()[1] = y;
        return this;
    }

    @Override
    public BlockPos.MutableBlockPos setZ(int z) {
        xyz.get()[2] = z;
        return this;
    }

    @Override
    public BlockPos.MutableBlockPos set(int x, int y, int z) {
        int[] a = xyz.get();
        a[0] = x;
        a[1] = y;
        a[2] = z;
        return this;
    }
}
