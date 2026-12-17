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

/**
 * The blocks around one entity, filled ahead by Rust (plan 5.2, layout in docs/ordered-abi.md). Use side (owner thread, while the
 * entity ticks): state/fluid return the chunk's own instances, or null for "use the original". Fill side: LookBatch reserves the
 * area with prepare() and Rust writes states() and reads(); LookBatch then calls {@link #filled()} for an item with status OK.
 * Frozen interface (the methods of the stub); additions: filled(), containsCells(), free(), and the global switch {@link #off}.
 * Owner: part A.
 *
 * <p>Why a hit is exact: the stored number is the PathTable number Rust read from the native copy of the section, and
 * {@link PathColumn#state} gives back the very BlockState instance that number was made for (PathTable maps instances, not equal
 * values). {@link #valid()} returns true only while every copy the fill read still has the version it had then and the table
 * generation is the same; every block write to such a copy raises its version first (PathColumn), on any thread, so a write made
 * since the fill (by this entity itself too: doors, farmland, pressure plates) is seen. Positions outside the area, an unfilled
 * slab, a changed read set: null, and the caller runs the original. The chunk read by the original is the LevelChunk whose
 * PalettedContainers own those copies (empty sections are copied as air, as LevelChunk.getBlockState answers them).
 *
 * <p>Use rules for callers (the use-site mixins): only for the entity that owns the slab while it ticks (Ordered.slab), only when
 * the level the original would read is that entity's level, never outside the build height, never in a debug level. The owner must
 * hold a BlockEpoch pin from the gather until it stops using the slab (Ordered.loopEnd), because valid() reads the versions at the
 * copies' native addresses.
 */
public final class Slab {
    /** Largest edge in cells. */
    public static final int MAX_EDGE = 8;
    private static final Unsafe U = unsafe();
    private static final int BYTES = 2 * MAX_EDGE * MAX_EDGE * MAX_EDGE;
    /** Set by Audit after a mismatch, which cannot happen by construction: every slab is then unused for the rest of the run. */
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

    /** Origin and size of the area, in block coordinates. */
    public int x0, y0, z0, sx, sy, sz;
    final ReadSet reads = new ReadSet();
    private long states;
    /** Where states() records its block, so that the window's Cleaner can free it; null for a slab outside a window. */
    Window.Natives natives;
    /** The pay model of the window's owner (set once when the window is made): no thread-local lookup per answered read. */
    PayModel pay;
    private volatile boolean filled;
    /**
     * The sections whose copies the fill may read: chunk, section index and the block container the chunk held at gather time.
     * At most 2 x 2 columns of 2 sections (an edge of 8 cells). See {@link #sectionsCurrent}.
     */
    private final net.minecraft.world.level.chunk.LevelChunk[] chunks = new net.minecraft.world.level.chunk.LevelChunk[8];
    private final int[] sectionIndex = new int[8];
    private final Object[] containers = new Object[8];
    private int sectionCount;
    /** Use-side counters of this slab (owner thread only); Ordered/PayModel may read them. */
    public int hits, misses;

    /** Reserves the area for a fill; false when it is larger than MAX_EDGE on an edge. */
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

    /** Gather side: the fill may read the copy of this section; false when there is no room (the slab must then not be used). */
    public boolean section(net.minecraft.world.level.chunk.LevelChunk chunk, int index) {
        if (sectionCount == chunks.length) return false;
        chunks[sectionCount] = chunk;
        sectionIndex[sectionCount] = index;
        containers[sectionCount++] = chunk.getSection(index).getStates();
        return true;
    }

    /**
     * Whether every section the fill read still holds the block container it had at gather time. A container or section that a mod
     * replaced in a loaded chunk keeps its old copy, whose version never moves again, so the read set alone cannot see it
     * (PathSearch.currentNow checks the same). Checked once per entity tick, at its first slab use.
     */
    public boolean sectionsCurrent() {
        for (int i = 0; i < sectionCount; i++) if (chunks[i].getSection(sectionIndex[i]).getStates() != containers[i]) return false;
        return true;
    }

    /** Loop end (owner thread): drops the chunks and containers, so a window between loops keeps no level alive. Never read again before prepare(). */
    void forget() {
        java.util.Arrays.fill(chunks, 0, sectionCount, null);
        java.util.Arrays.fill(containers, 0, sectionCount, null);
        sectionCount = 0;
    }

    /** Native address of the u16 state ids, index ((y-y0)*sz + (z-z0))*sx + (x-x0); 1 KB, made on first use, kept until free(). */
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

    /** The fill of this slab succeeded (item status OK) and its read set is complete. Called by LookBatch before the claim is DONE. */
    public void filled() {
        filled = true;
    }

    /** Gives the native memory back; the slab can be prepared again later. Only when no batch may still write into it, and never for a slab of a window (its Cleaner frees). */
    public void free() {
        filled = false;
        if (states != 0) U.freeMemory(states);
        states = 0;
    }

    /** The block state at the position, or null when the original must run. */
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

    /** The fluid state at the position, or null when the original must run. Level.getFluidState is the block's fluid state there. */
    public FluidState fluid(int x, int y, int z) {
        BlockState state = state(x, y, z);
        return state == null ? null : state.getFluidState();
    }

    /** Whether the cells the box touches lie inside the area. */
    public boolean contains(AABB box) {
        return containsCells(Mth.floor(box.minX), Mth.floor(box.minY), Mth.floor(box.minZ), Mth.floor(box.maxX), Mth.floor(box.maxY), Mth.floor(box.maxZ));
    }

    /** Whether the cells from (x1, y1, z1) to (x2, y2, z2), both included, lie inside the area. */
    public boolean containsCells(int x1, int y1, int z1, int x2, int y2, int z2) {
        return x1 >= x0 && y1 >= y0 && z1 >= z0 && x2 < x0 + sx && y2 < y0 + sy && z2 < z0 + sz;
    }

    /** Whether the fill is done and nothing it read has changed. */
    public boolean valid() {
        return filled && !off && states != 0 && reads.valid(PathColumn.VERSIONS, PathColumn.generation());
    }

    // ----- use-site helpers for the mixins -----

    /**
     * The slab of {@code self} if a read of {@code level} at this moment may come from it: kind on, self ticking with a slab on this
     * thread, the level is self's own, not a debug level, and no profiler is running (Level.getBlockState counts "getChunk" in the
     * profiler; a skipped read would change the profile, so with /debug or /perf running every read is the original).
     */
    public static Slab of(Entity self, Level level) {
        if (off || !OrderedFlag.ON || level != self.level() || !open()) return null;
        Slab slab = Ordered.slabIfOn(self);
        if (slab == null || level.isDebug() || Profiler.get() != InactiveProfiler.INSTANCE) return null;
        return slab;
    }

    /** null while not checked yet, then why the kind is off ("" = open). */
    private static volatile String gate;

    /**
     * The scanner gate of SLAB: no foreign mixin on the reads themselves (LevelChunk, Level, ServerLevel) or on BlockCollisions'
     * cursor and chunk lookup. Checked once. Mixins on the entity methods whose reads are replaced do not close it: a slab answer is
     * the very BlockState instance Level.getBlockState returns at whatever position it is handed, so an inject, ModifyArg,
     * ModifyReturnValue or WrapOperation around those reads sees the same values. A foreign Redirect or injector at the exact
     * redirected call clashes when mixins are applied, which this runtime gate cannot change; those are left out in OrderedPlugin
     * (FEET_CLASH, COLLIDE_CLASH).
     */
    static boolean open() {
        String g = gate;
        if (g == null) {
            synchronized (Slab.class) {
                if ((g = gate) == null) {
                    java.util.Set<String> foreign = Audit.foreign(new Class<?>[] {net.minecraft.world.level.BlockCollisions.class}, "computeNext", "getChunk", "m_186411_", "method_29283", "<init>");
                    foreign.addAll(Audit.foreign(new Class<?>[] {net.minecraft.world.level.chunk.LevelChunk.class, Level.class}, READS));
                    try {
                        foreign.addAll(Audit.foreign(new Class<?>[] {Class.forName("net.minecraft.server.level.ServerLevel", false, Level.class.getClassLoader())}, READS));
                    } catch (ClassNotFoundException | LinkageError e) {
                        // Client only.
                    }
                    gate = g = foreign.isEmpty() ? "" : "changed by " + foreign;
                    rustcore.RustCore.LOG.info("[ruby] ordered slab: {}", g.isEmpty() ? "on" : "off, " + g);
                }
            }
        }
        return g.isEmpty();
    }

    /** The reads themselves. */
    private static final String[] READS = {"getBlockState", "m_8055_", "method_8320", "getFluidState", "m_6425_", "m_62814_", "method_8316", "method_12234"};

    /**
     * The chunk lookup the original read makes: Level.getBlockState and getFluidState get the chunk with load = true, which on a
     * miss in ServerChunkCache's small cache adds a TicketType.UNKNOWN ticket and stores the chunk in that cache. The slab only
     * replaces the section and palette read after it, so tickets, the cache and with them chunk unloading stay as with ordered off. It comes
     * before the slab read, in the original's order; for a FULL chunk it runs no task.
     */
    private static void touch(Level level, BlockPos pos) {
        level.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
    }

    /**
     * One in SAMPLE slab answers is timed for the pay model, each over REPEAT reads on both sides: one read takes a few ns, and
     * System.nanoTime on Windows moves in 100 ns steps, so a single read cannot be timed. The counts live in the slab, which only its
     * owner's thread uses, so no cache line is shared between region threads, and they only move when a slab is there to answer.
     */
    private static final int SAMPLE = 1024, REPEAT = 16;
    private int sampled, audited;
    /** Keeps the timed reads from being removed by the JIT. */
    private static int sink;

    /** A slab answer was used, not timed (no allocation on this path). */
    public void answered() {
        PayModel p = pay;
        if (p != null) p.hit(Kind.SLAB, 0);
    }

    /** Whether this use is timed; then the caller calls {@link #answered(int, int, int, java.util.function.Supplier)} for it. */
    public boolean sample() {
        return (++sampled & (SAMPLE - 1)) == 0;
    }

    /** Whether this answer is compared with the original (Audit.compare with this slab's own count). */
    public boolean audit() {
        return Audit.compare(++audited);
    }

    /**
     * A sampled slab answer at (x, y, z) was used: REPEAT slab reads there are timed, then REPEAT original reads ({@code original},
     * whose results are dropped; it has no effect: the chunk is loaded and in the cache, no profiler runs), and both go to the pay
     * model per read: the check time stands for the SAMPLE answers it samples. So the kind is judged on what it saves.
     */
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

    /** level.getBlockState(pos), from the slab when it can answer. */
    public static BlockState read(Entity self, Level level, BlockPos pos, String where) {
        Slab slab = of(self, level);
        if (slab != null && !level.isOutsideBuildHeight(pos)) {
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

    /** level.getFluidState(pos), from the slab when it can answer (the block's own fluid state, as LevelChunk.getFluidState). */
    public static FluidState readFluid(Entity self, Level level, BlockPos pos, String where) {
        Slab slab = of(self, level);
        if (slab != null && !level.isOutsideBuildHeight(pos)) {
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
