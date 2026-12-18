package rustcore.ordered;

import net.minecraft.util.profiling.Profiler;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import rustcore.PathColumn;
import sun.misc.Unsafe;

/** Native 3D block-state slab filled by Rust for an entity's current tick; returns null on any miss so vanilla runs.
 * Hold a BlockEpoch pin from gather through the last read; filled publishes only after state and read buffers are written. */
public final class Slab {
    public static final int MAX_EDGE = 8;
    private static final Unsafe U = unsafe();
    private static final int BYTES = 2 * MAX_EDGE * MAX_EDGE * MAX_EDGE;
    public static volatile boolean off;

    private static Unsafe unsafe() {
        try {
            java.lang.reflect.Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("ruby: no Unsafe for slabs", e);
        }
    }

    public int x0, y0, z0, sx, sy, sz;
    final ReadSet reads = new ReadSet();
    private long states;
    Window.Natives natives;
    PayModel pay;
    private volatile boolean filled;
    private final net.minecraft.world.level.chunk.LevelChunk[] chunks = new net.minecraft.world.level.chunk.LevelChunk[8];
    private final int[] sectionIndex = new int[8];
    private final Object[] containers = new Object[8];
    private int sectionCount;
    public int hits, misses;

    public boolean prepare(int x0, int y0, int z0, int sx, int sy, int sz) {
        filled = false;
        if (sx > MAX_EDGE || sy > MAX_EDGE || sz > MAX_EDGE || sx < 1 || sy < 1 || sz < 1) return false;
        this.x0 = x0;
        this.y0 = y0;
        this.z0 = z0;
        this.sx = sx;
        this.sy = sy;
        this.sz = sz;
        reads.clear();
        java.util.Arrays.fill(chunks, 0, sectionCount, null);
        java.util.Arrays.fill(containers, 0, sectionCount, null);
        sectionCount = 0;
        hits = 0;
        misses = 0;
        return true;
    }

    public boolean section(net.minecraft.world.level.chunk.LevelChunk chunk, int index) {
        if (sectionCount == chunks.length) return false;
        chunks[sectionCount] = chunk;
        sectionIndex[sectionCount] = index;
        containers[sectionCount++] = chunk.getSection(index).getStates();
        return true;
    }

    /** Verifies each gathered chunk section still holds the same block container (replaced containers freeze their old copy version). */
    public boolean sectionsCurrent() {
        for (int i = 0; i < sectionCount; i++) if (chunks[i].getSection(sectionIndex[i]).getStates() != containers[i]) return false;
        return true;
    }

    /** Owner thread at loop end: clears chunk/container refs so idle windows do not retain levels. */
    void forget() {
        java.util.Arrays.fill(chunks, 0, sectionCount, null);
        java.util.Arrays.fill(containers, 0, sectionCount, null);
        sectionCount = 0;
    }

    public long states() {
        if (states == 0) {
            states = U.allocateMemory(BYTES);
            if (natives != null) natives.add(states);
        }
        return states;
    }

    public ReadSet reads() {
        return reads;
    }

    /** Publishes a completed native fill; called by LookBatch before marking the claim DONE. */
    public void filled() {
        filled = true;
    }

    /** Frees native memory when no batch can write to it; never call on window-owned slabs (freed by Cleaner). */
    public void free() {
        filled = false;
        if (states != 0) U.freeMemory(states);
        states = 0;
    }

    public BlockState state(int x, int y, int z) {
        int dx = x - x0, dy = y - y0, dz = z - z0;
        if (dx < 0 || dy < 0 || dz < 0 || dx >= sx || dy >= sy || dz >= sz || !valid()) {
            misses++;
            return null;
        }
        BlockState state = PathColumn.state(U.getShort(states + 2L * ((dy * sz + dz) * sx + dx)) & 0xFFFF);
        if (state == null) misses++;
        else hits++;
        return state;
    }

    public FluidState fluid(int x, int y, int z) {
        BlockState state = state(x, y, z);
        return state == null ? null : state.getFluidState();
    }

    public boolean contains(AABB box) {
        return containsCells(Mth.floor(box.minX), Mth.floor(box.minY), Mth.floor(box.minZ), Mth.floor(box.maxX), Mth.floor(box.maxY), Mth.floor(box.maxZ));
    }

    public boolean containsCells(int x1, int y1, int z1, int x2, int y2, int z2) {
        return x1 >= x0 && y1 >= y0 && z1 >= z0 && x2 < x0 + sx && y2 < y0 + sy && z2 < z0 + sz;
    }

    public boolean valid() {
        return filled && !off && states != 0 && reads.valid(PathColumn.VERSIONS, PathColumn.generation());
    }


    /** Returns the active slab for self in level, or null if debug level or profiler is active (to preserve profiler counts). */
    public static Slab of(Entity self, Level level) {
        if (off || !OrderedFlag.ON || level != self.level() || !open()) return null;
        Slab slab = Ordered.slabIfOn(self);
        if (slab == null || level.isDebug() || Profiler.get() != InactiveProfiler.INSTANCE) return null;
        return slab;
    }

    private static volatile String gate;

    /** Disables slabs if foreign mixins touch block/fluid read methods or BlockCollisions chunk lookup. */
    static boolean open() {
        String g = gate;
        if (g == null) {
            synchronized (Slab.class) {
                if ((g = gate) == null) {
                    java.util.Set<String> foreign = Audit.foreign(new Class<?>[] {net.minecraft.world.level.BlockCollisions.class}, "computeNext", "getChunk", "m_186411_", "method_29283", "<init>");
                    foreign.addAll(Audit.foreign(new Class<?>[] {net.minecraft.world.level.chunk.LevelChunk.class, Level.class}, READS));
                    try {
                        foreign.addAll(Audit.foreign(new Class<?>[] {net.minecraft.server.level.ServerLevel.class}, READS));
                    } catch (LinkageError e) {
                        // Client only.
                    }
                    gate = g = foreign.isEmpty() ? "" : "changed by " + foreign;
                    rustcore.RustCore.LOG.info("[ruby] ordered slab: {}", g.isEmpty() ? "on" : "off, " + g);
                }
            }
        }
        return g.isEmpty();
    }

    private static final String[] READS = {"getBlockState", "m_8055_", "method_8320", "getFluidState", "m_6425_", "m_62814_", "method_8316", "method_12234"};

    /** Runs Level.getChunk before the slab read to preserve vanilla ServerChunkCache cache/ticket
     * side effects and chunk unloading behavior. */
    private static void touch(Level level, BlockPos pos) {
        level.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
    }

    private static final int SAMPLE = 1024, REPEAT = 16;
    private int sampled, audited;
    private static int sink;

    public void answered() {
        PayModel p = pay;
        if (p != null) p.hit(Kind.SLAB, 0);
    }

    public boolean sample() {
        return (++sampled & (SAMPLE - 1)) == 0;
    }

    public boolean audit() {
        return Audit.compare(++audited);
    }

    /** Times repeated slab vs original reads to report savings to the pay model. */
    public void answered(int x, int y, int z, java.util.function.Supplier<Object> original) {
        PayModel p = pay;
        if (p == null) return;
        int s = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < REPEAT; i++) if (state(x, y, z) != null) s++;
        long t1 = System.nanoTime();
        for (int i = 0; i < REPEAT; i++) if (original.get() != null) s++;
        long t2 = System.nanoTime();
        sink += s;
        p.hit(Kind.SLAB, (t1 - t0) * SAMPLE / REPEAT);
        p.vanilla(Kind.SLAB, (t2 - t1) / REPEAT);
    }

    /** Serves level.getBlockState from the slab when valid, after touching the chunk. */
    public static BlockState read(Entity self, Level level, BlockPos pos, String where) {
        Slab slab = of(self, level);
        if (slab != null && level.isInValidBounds(pos)) {
            // First, as the original does; a second lookup of the same chunk (a miss below, an audit) hits the cache.
            touch(level, pos);
            BlockState state = slab.state(pos.getX(), pos.getY(), pos.getZ());
            if (state != null) {
                if (slab.audit()) return Audit.state(state, level.getBlockState(pos), pos.getX(), pos.getY(), pos.getZ(), where);
                if (slab.sample()) slab.answered(pos.getX(), pos.getY(), pos.getZ(), () -> level.getBlockState(pos));
                else slab.answered();
                return state;
            }
        }
        return level.getBlockState(pos);
    }

    /** Serves level.getFluidState from the slab when valid, after touching the chunk. */
    public static FluidState readFluid(Entity self, Level level, BlockPos pos, String where) {
        Slab slab = of(self, level);
        if (slab != null && level.isInValidBounds(pos)) {
            // First, as the original does; a second lookup of the same chunk (a miss below, an audit) hits the cache.
            touch(level, pos);
            FluidState fluid = slab.fluid(pos.getX(), pos.getY(), pos.getZ());
            if (fluid != null) {
                if (slab.audit()) return Audit.fluid(fluid, level.getFluidState(pos), pos.getX(), pos.getY(), pos.getZ(), where);
                if (slab.sample()) slab.answered(pos.getX(), pos.getY(), pos.getZ(), () -> level.getFluidState(pos));
                else slab.answered();
                return fluid;
            }
        }
        return level.getFluidState(pos);
    }
}
