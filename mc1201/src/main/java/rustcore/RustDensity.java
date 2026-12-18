package rustcore;

import java.lang.ref.Cleaner;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import sun.misc.Unsafe;

/** DensityFunction leaf evaluated in Rust; opaque to NoiseChunk so it does not wrap inner parts.
 * In checking mode, also runs the original and returns its value. */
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
    private final boolean cell;
    private final double min, max;
    private final int x, z, size;
    private final Visitor chunk;
    private DensityFunction fallback;
    /** Under a Java FlatCache, wrap fallback eagerly during mapAll because lazy wrapping
     * inside computeIfAbsent would throw. */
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
            // On NaN (Rust error or genuine NaN), let the original decide.
            double right = fallback().compute(at);
            if (right == right) formulas.failed(this, "at " + at.blockX() + " " + at.blockY() + " " + at.blockZ());
            return right;
        }
        double right = original.compute(at);
        formulas.compare(this, value, right, at.blockX(), at.blockY(), at.blockZ());
        return right;
    }

    public boolean quick() {
        return !check;
    }

    /** Highest block above limit, Integer.MAX_VALUE if none, or Integer.MIN_VALUE on Rust error. */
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

    /** Lazily wraps the original with the chunk's visitor on first Rust error. */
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

    /** Matches vanilla NoiseChunk deduplication: includes min/max bounds and original
     * so two leaves merge only where their originals would. */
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
