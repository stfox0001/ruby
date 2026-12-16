package rustcore;

import java.lang.ref.Cleaner;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import sun.misc.Unsafe;

/**
 * A formula that Rust calculates. To the original it is a single step without parts, so a chunk does not copy what is
 * inside of it. The checking kind also runs the original and returns its value.
 */
public final class RustDensity implements DensityFunction {
    private static final Unsafe U = SettledFluids.UNSAFE;
    private static final ThreadLocal<Buffer> BUFFERS = ThreadLocal.withInitial(Buffer::new);

    private static final Cleaner CLEANER = Cleaner.create();

    private static final class Buffer {
        private final long[] address = new long[1];
        private int room;

        Buffer() {
            long[] last = address;
            CLEANER.register(this, () -> U.freeMemory(last[0]));
        }

        long with(int count) {
            if (count > room) {
                int more = Math.max(count, 256);
                long fresh = U.allocateMemory(20L * more);
                U.freeMemory(address[0]);
                address[0] = fresh;
                room = more;
            }
            return address[0];
        }
    }

    final Terrain.Formulas formulas;
    final int node;
    final DensityFunction original;
    private final boolean check;
    /** Whether it stands where the original asks for all blocks of a cell; caches inside of the original behave differently there. */
    private final boolean cell;
    private final double min, max;
    /** The chunk in steps of 4 blocks; the size is -1 until a chunk takes the formula. */
    private final int x, z, size;
    /** Fast kind: the visitor of the chunk (NoiseChunk.wrap), so that a Rust error can run the original as the chunk would. */
    private final Visitor chunk;
    /** The original seen through {@link #chunk}, made at the first Rust error (or when the chunk wraps it, if {@link #eager}). */
    private DensityFunction fallback;
    /**
     * Fast kind under a flat_cache that stays in Java: NoiseChunk.FlatCache computes it while the chunk is still wrapping, where
     * fallback() must not wrap (HashMap.computeIfAbsent would throw), so the original is wrapped at once, where vanilla wraps it.
     */
    boolean eager;

    RustDensity(Terrain.Formulas formulas, int node, DensityFunction original, boolean check, boolean cell) {
        this(formulas, node, original, check, cell, original.minValue(), original.maxValue(), 0, 0, -1, null);
    }

    private RustDensity(Terrain.Formulas formulas, int node, DensityFunction original, boolean check, boolean cell, double min, double max, int x, int z, int size, Visitor chunk) {
        this.formulas = formulas;
        this.node = node;
        this.original = original;
        this.check = check;
        this.cell = cell;
        this.min = min;
        this.max = max;
        this.x = x;
        this.z = z;
        this.size = size;
        this.chunk = chunk;
    }

    /** The formula for a chunk, where flat parts are sampled every 4 blocks. */
    public RustDensity in(int x, int z, int size) {
        if (this.size >= 0 || !check && chunk == null && !formulas.program.flat(node)) return this;
        RustDensity placed = new RustDensity(formulas, node, original, check, cell, min, max, x, z, size, chunk);
        placed.eager = eager;
        placed.fallback = fallback;
        return placed;
    }

    @Override
    public double compute(FunctionContext at) {
        double value = NativeLib.terrainAt(formulas.handle, node, at.blockX(), at.blockY(), at.blockZ(), x, z, size);
        if (!check) {
            if (value == value) return value;
            // NaN after a Rust error (or a real NaN, then the original gives NaN too): the original decides, as in fillArray.
            double right = fallback().compute(at);
            if (right == right) formulas.failed(this, "at " + at.blockX() + " " + at.blockY() + " " + at.blockZ());
            return right;
        }
        double right = original.compute(at);
        formulas.compare(this, value, right, at.blockX(), at.blockY(), at.blockZ());
        return right;
    }

    /** Whether {@link #highest} may be used. While checking, the original asks for every height itself. */
    public boolean quick() {
        return !check;
    }

    /** The highest block where the formula is above the limit, or Integer.MAX_VALUE; Integer.MIN_VALUE after a Rust error (callers then use the original). */
    public int highest(int blockX, int blockZ, int top, int bottom, int step, double limit) {
        int y = NativeLib.terrainHighest(formulas.handle, node, blockX, blockZ, top, bottom, step, limit, x, z, size);
        if (y == Integer.MIN_VALUE) formulas.failed(this, "in the height search at " + blockX + " " + blockZ);
        return y;
    }

    public void compare(int highest, int right, int blockX, int blockZ) {
        formulas.compare(this, highest, right, blockX, 0, blockZ);
    }

    @Override
    public void fillArray(double[] values, ContextProvider provider) {
        int count = values.length;
        if (count == 0) return;
        long start = check ? System.nanoTime() : 0;
        long points = BUFFERS.get().with(count), out = points;
        int firstX = 0, firstY = 0, firstZ = 0, step = 0;
        boolean column = count > 1;
        for (int i = 0; i < count; i++) {
            FunctionContext at = provider.forIndex(i);
            int bx = at.blockX(), by = at.blockY(), bz = at.blockZ();
            if (i == 0) {
                firstX = bx;
                firstY = by;
                firstZ = bz;
            } else {
                if (i == 1) step = by - firstY;
                column &= bx == firstX && bz == firstZ && by == firstY + i * step;
            }
            long p = points + 8L * count + 12L * i;
            U.putInt(p, bx);
            U.putInt(p + 4, by);
            U.putInt(p + 8, bz);
        }
        int error = NativeLib.terrainFill(formulas.handle, node, points + 8L * count, count, column ? step : 0, x, z, size, out);
        if (error != 0) {
            // A Rust error must not break the chunk: the original fills the values, as it does without rustcore.
            formulas.failed(this, error + " while filling");
            fallback().fillArray(values, provider);
            return;
        }
        if (!check) {
            U.copyMemory(null, out, values, Unsafe.ARRAY_DOUBLE_BASE_OFFSET, 8L * count);
            return;
        }
        double[] mine = new double[count];
        int[] where = new int[3 * count];
        U.copyMemory(null, out, mine, Unsafe.ARRAY_DOUBLE_BASE_OFFSET, 8L * count);
        U.copyMemory(null, points + 8L * count, where, Unsafe.ARRAY_INT_BASE_OFFSET, 12L * count);
        long middle = System.nanoTime();
        original.fillArray(values, provider);
        formulas.time(middle - start, System.nanoTime() - middle);
        for (int i = 0; i < count; i++) formulas.compare(this, mine[i], values[i], where[3 * i], where[3 * i + 1], where[3 * i + 2]);
    }

    /**
     * The original as the chunk sees it, with the chunk's flat_cache, cache_2d and cache_once. The fast kind lets the chunk wrap
     * them only at the first Rust error, so nothing is calculated before; leaves hold no interpolated or cell caches.
     */
    private DensityFunction fallback() {
        if (check || chunk == null) return original;
        if (fallback == null) fallback = original.mapAll(chunk);
        return fallback;
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        if (check) return visitor.apply(new RustDensity(formulas, node, original.mapAll(visitor), true, cell, min, max, x, z, size, null));
        if (size >= 0 || chunk != null) return visitor.apply(this);
        RustDensity copy = new RustDensity(formulas, node, original, false, cell, min, max, x, z, size, visitor);
        copy.eager = eager;
        if (eager) copy.fallback = original.mapAll(visitor);
        return visitor.apply(copy);
    }

    @Override
    public double minValue() {
        return min;
    }

    @Override
    public double maxValue() {
        return max;
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        return original.codec();
    }

    /**
     * A chunk keeps one copy of equal formulas. The limits count too, because the original skips parts because of them. The
     * original must be equal too: the checking kind runs it, the fast kind after a Rust error (a node can stand for originals
     * with and without cache_once). So two leaves are one in a chunk exactly where their originals are one in vanilla.
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof RustDensity r && r.formulas == formulas && r.node == node && r.check == check && r.cell == cell
            && Double.doubleToRawLongBits(r.min) == Double.doubleToRawLongBits(min) && Double.doubleToRawLongBits(r.max) == Double.doubleToRawLongBits(max)
            && r.original.equals(original);
    }

    @Override
    public int hashCode() {
        return node * 31 + (check ? 1 : 0) + (cell ? 2 : 0);
    }

    @Override
    public String toString() {
        return "Rust#" + node;
    }
}
