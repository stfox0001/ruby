package rustcore;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.core.Holder;
import net.minecraft.util.CubicSpline;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import rustcore.mixin.BlendedNoiseAccess;
import rustcore.mixin.EndIslandAccess;
import rustcore.mixin.ImprovedNoiseAccess;
import rustcore.mixin.NormalNoiseAccess;
import rustcore.mixin.PerlinNoiseAccess;
import rustcore.mixin.SimplexNoiseAccess;

/**
 * Translates the formulas of one dimension for density.rs. Only the original types are translated, all of them from data,
 * so formulas of mods and data packs need no rules of their own. Other types stay in Java, with their parts in Rust.
 */
final class TerrainProgram {
    /** How the original samples a formula, because its caches depend on that. */
    enum Use {
        /** Blocks one by one. */
        SINGLE,
        /** The corners of the cells, for interpolation. */
        CORNERS,
        /** All blocks of a cell, where cache_once may return the value of another block. */
        CELL
    }

    private static final int NO = -1;
    private static final int TALL = 256, FLAT = 512;

    private record Words(long[] words) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Words w && Arrays.equals(words, w.words);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(words);
        }
    }

    private record Info(boolean tall, boolean flat, boolean heavy) {}

    final Map<String, Integer> unknown = new TreeMap<>();
    private final LongArrayList out = new LongArrayList();
    private final Map<Words, Integer> known = new HashMap<>();
    private final int[] counts = new int[6];
    private final Map<Integer, Info> nodes = new HashMap<>(), splines = new HashMap<>();
    private final Map<Object, Integer> noises = new IdentityHashMap<>();
    private final Map<DensityFunction, Integer> withOnce = new IdentityHashMap<>(), withoutOnce = new IdentityHashMap<>();
    /** The cache_2d that a flat_cache fills when the NoiseChunk is made, see {@link #fillers}. */
    private final Set<DensityFunction> filled = new HashSet<>();

    long[] words() {
        return out.toLongArray();
    }

    int size() {
        return nodes.size();
    }

    boolean flat(int node) {
        return nodes.get(node).flat;
    }

    /** Whether the formula contains noise. Without it, Java is faster than the way to Rust. */
    boolean heavy(int node) {
        return nodes.get(node).heavy;
    }

    /** The number of the formula in Rust, or -1 if a part of it has to stay in Java. */
    int node(DensityFunction f, Use use) {
        Map<DensityFunction, Integer> done = use == Use.CELL ? withoutOnce : withOnce;
        Integer old = done.get(f);
        if (old != null) return old;
        int node = translate(f, use);
        done.put(f, node);
        return node;
    }

    private int translate(DensityFunction f, Use use) {
        if (f instanceof RustDensity r) return r.node;
        // Retain the dynamic bound and fallback in Java; rebuild the two input graphs separately.
        if (f instanceof DensityFunctions.FindTopSurface) return NO;
        if (f instanceof DensityFunctions.HolderHolder h) return node(h.function().value(), use);
        if (Foreign.in(f.getClass())) return NO;
        if (f instanceof DensityFunctions.Constant c) return constant(c.value());
        if (f == DensityFunctions.BlendAlpha.INSTANCE) return constant(1);
        if (f == DensityFunctions.BlendOffset.INSTANCE) return constant(0);
        // Nothing is blended, because chunks next to old terrain are left to the original.
        if (f instanceof DensityFunctions.BlendDensity b) return node(b.input(), use);
        if (f instanceof DensityFunctions.Marker m) {
            return switch (m.type()) {
                case FlatCache -> {
                    int a = node(m.wrapped(), Use.SINGLE);
                    yield a == NO ? NO : node(35, info(a).tall, true, info(a).heavy, a);
                }
                case Cache2D -> {
                    // A new NoiseChunk.Cache2D returns 0 at block column (1875066, 1875066) until it is asked elsewhere
                    // (ChunkPos.INVALID_CHUNK_POS); Rust has no such start. It is never seen when a flat_cache fills it first.
                    if (!filled.contains(unwrapped(m))) yield NO;
                    // Translated the same for every use, like the part in Terrain.Builder.rebuild: equal markers share one cache.
                    int a = node(m.wrapped(), Use.CELL);
                    // Otherwise it returns the height that was asked for first.
                    yield a == NO || info(a).tall ? NO : node(36, false, info(a).flat, info(a).heavy, a);
                }
                case CacheOnce -> use == Use.CELL ? NO : node(m.wrapped(), use);
                default -> NO;
            };
        }
        if (f instanceof DensityFunctions.MulOrAdd m) {
            int a = node(m.input(), use);
            return a == NO ? NO : of(m.specificType() == DensityFunctions.MulOrAdd.Type.MUL ? 31 : 32, a, bits(m.argument()));
        }
        if (f instanceof DensityFunctions.Ap2 t) {
            // NoiseChunk unwraps holders, and Ap2.mapAll then makes a MulOrAdd of a constant (TwoArgumentSimpleFunction.create).
            if (t.type() == DensityFunctions.TwoArgumentSimpleFunction.Type.ADD || t.type() == DensityFunctions.TwoArgumentSimpleFunction.Type.MUL) {
                // Then the chunk runs a MulOrAdd and a Constant, so a mod must not have changed those either.
                boolean constant = bare(t.argument1()) instanceof DensityFunctions.Constant || bare(t.argument2()) instanceof DensityFunctions.Constant;
                if (constant && Foreign.in(DensityFunctions.MulOrAdd.class, DensityFunctions.Constant.class)) return NO;
                int op = t.type() == DensityFunctions.TwoArgumentSimpleFunction.Type.MUL ? 31 : 32;
                if (bare(t.argument1()) instanceof DensityFunctions.Constant c) {
                    int a = node(t.argument2(), use);
                    return a == NO ? NO : of(op, a, bits(c.value()));
                }
                if (bare(t.argument2()) instanceof DensityFunctions.Constant c) {
                    int a = node(t.argument1(), use);
                    return a == NO ? NO : of(op, a, bits(c.value()));
                }
            }
            int a = node(t.argument1(), use), b = node(t.argument2(), use);
            if (a == NO || b == NO) return NO;
            return switch (t.type()) {
                case ADD -> of(27, a, b);
                case MUL -> of(28, a, b);
                case MIN -> of(29, a, b, bits(t.argument2().minValue()));
                case MAX -> of(30, a, b, bits(t.argument2().maxValue()));
            };
        }
        if (f instanceof DensityFunctions.Mapped m) {
            // Only the upper bound of the surface search divides; the shared library has no such step, so it stays in Java.
            if (m.type() == DensityFunctions.Mapped.Type.INVERT) return NO;
            int a = node(m.input(), use);
            int kind = switch (m.type()) {
                case ABS -> 0;
                case SQUARE -> 1;
                case CUBE -> 2;
                case HALF_NEGATIVE -> 3;
                case QUARTER_NEGATIVE -> 4;
                case SQUEEZE -> 5;
                case INVERT -> throw new IllegalStateException();
            };
            return a == NO ? NO : node(33, info(a).tall, info(a).flat, info(a).heavy, kind, a);
        }
        if (f instanceof DensityFunctions.Clamp c) {
            int a = node(c.input(), use);
            return a == NO ? NO : of(34, a, bits(c.minValue()), bits(c.maxValue()));
        }
        if (f instanceof DensityFunctions.RangeChoice r) {
            int a = node(r.input(), use), b = node(r.whenInRange(), use), c = node(r.whenOutOfRange(), use);
            if (a == NO || b == NO || c == NO) return NO;
            Info i = join(info(a), join(info(b), info(c)));
            return node(23, i.tall, i.flat, i.heavy, a, bits(r.minInclusive()), bits(r.maxExclusive()), b, c);
        }
        if (f instanceof DensityFunctions.YClampedGradient g) {
            return node(24, true, false, false, bits(g.fromY()), bits(g.toY()), bits(g.fromValue()), bits(g.toValue()));
        }
        if (f instanceof DensityFunctions.Noise n) {
            int noise = normal(n.noise());
            return noise == NO ? NO : node(17, n.yScale() != 0, false, true, noise, bits(n.xzScale()), bits(n.yScale()));
        }
        if (f instanceof DensityFunctions.ShiftA s) return shift(18, false, s.offsetNoise());
        if (f instanceof DensityFunctions.ShiftB s) return shift(19, false, s.offsetNoise());
        if (f instanceof DensityFunctions.Shift s) return shift(20, true, s.offsetNoise());
        if (f instanceof DensityFunctions.ShiftedNoise s) {
            int x = node(s.shiftX(), use), y = node(s.shiftY(), use), z = node(s.shiftZ(), use), noise = normal(s.noise());
            if (x == NO || y == NO || z == NO || noise == NO) return NO;
            Info i = join(info(x), join(info(y), info(z)));
            return node(21, i.tall || s.yScale() != 0, i.flat, true, x, y, z, bits(s.xzScale()), bits(s.yScale()), noise);
        }
        if (f instanceof DensityFunctions.WeirdScaledSampler w) {
            int a = node(w.input(), use), noise = normal(w.noise());
            if (a == NO || noise == NO) return NO;
            int second = w.rarityValueMapper() == DensityFunctions.WeirdScaledSampler.RarityValueMapper.TYPE2 ? 1 : 0;
            return node(22, true, info(a).flat, true, a, noise, second);
        }
        if (f instanceof DensityFunctions.Spline s) {
            int spline = spline(s.spline(), use);
            if (spline == NO) return NO;
            Info i = splines.get(spline);
            return node(37, i.tall, i.flat, true, spline);
        }
        if (f.getClass() == BlendedNoise.class && !Foreign.in(PerlinNoise.class, ImprovedNoise.class)) {
            BlendedNoiseAccess b = (BlendedNoiseAccess) f;
            return node(25, true, false, true, perlin(b.rustcore$low()), perlin(b.rustcore$high()), perlin(b.rustcore$main()),
                bits(b.rustcore$xz()), bits(b.rustcore$y()), bits(b.rustcore$xzFactor()), bits(b.rustcore$yFactor()), bits(b.rustcore$smear()));
        }
        if (f instanceof DensityFunctions.EndIslandDensityFunction && !Foreign.in(SimplexNoise.class)) return node(26, false, false, true, simplex(((EndIslandAccess) f).rustcore$noise()));
        if (f != DensityFunctions.BeardifierMarker.INSTANCE) unknown.merge(f.getClass().getName(), 1, Integer::sum);
        return NO;
    }

    /**
     * Notes the cache_2d that are the direct part of a flat_cache. NoiseChunk makes all formulas when it starts, and a
     * flat_cache then asks its part at the corner columns of the chunk (multiples of 4), so the shared Cache2D never shows
     * its start value. Equal markers share one Cache2D in a NoiseChunk.
     */
    void fillers(NoiseRouter r) {
        r.mapAll(f -> {
            if (f instanceof DensityFunctions.Marker m && m.type() == DensityFunctions.Marker.Type.FlatCache
                && bare(m.wrapped()) instanceof DensityFunctions.Marker c && c.type() == DensityFunctions.Marker.Type.Cache2D) filled.add(unwrapped(c));
            return f;
        });
    }

    /** `f` as NoiseChunk compares it: without registry references. */
    private static DensityFunction unwrapped(DensityFunction f) {
        return f.mapAll(p -> p instanceof DensityFunctions.HolderHolder h ? h.function().value() : p);
    }

    /** `f` without the registry references around it, as NoiseChunk sees it. */
    private static DensityFunction bare(DensityFunction f) {
        while (f instanceof DensityFunctions.HolderHolder h) f = h.function().value();
        return f;
    }

    private static long bits(double v) {
        return Double.doubleToRawLongBits(v);
    }

    private Info info(int node) {
        return nodes.get(node);
    }

    private static Info join(Info a, Info b) {
        return new Info(a.tall || b.tall, a.flat || b.flat, a.heavy || b.heavy);
    }

    /** Writes a record once; `counter` is the list in Rust that it goes to. */
    private int write(int counter, long... words) {
        return known.computeIfAbsent(new Words(words), w -> {
            for (long word : words) out.add(word);
            return counts[counter]++;
        });
    }

    private int node(int op, boolean tall, boolean flat, boolean heavy, long... arguments) {
        long[] words = new long[arguments.length + 1];
        words[0] = op | (tall ? TALL : 0) | (flat ? FLAT : 0);
        System.arraycopy(arguments, 0, words, 1, arguments.length);
        int node = write(5, words);
        nodes.put(node, new Info(tall, flat, heavy));
        return node;
    }

    private int constant(double v) {
        return node(16, false, false, false, bits(v));
    }

    /** An operation whose only part is `a`, followed by numbers; or by `b` for those with two parts. */
    private int of(int op, int a, long... more) {
        Info i = info(a);
        if (op >= 27 && op <= 30) i = join(i, info((int) more[0]));
        long[] arguments = new long[more.length + 1];
        arguments[0] = a;
        System.arraycopy(more, 0, arguments, 1, more.length);
        return node(op, i.tall, i.flat, i.heavy, arguments);
    }

    private int shift(int op, boolean tall, DensityFunction.NoiseHolder holder) {
        int noise = normal(holder);
        return noise == NO ? NO : node(op, tall, false, true, noise);
    }

    private int spline(CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> spline, Use use) {
        if (Foreign.in(spline.getClass())) return NO;
        int number;
        Info info;
        if (spline instanceof CubicSpline.Constant<?, ?> c) {
            number = write(4, 4, Float.floatToRawIntBits(c.value()) & 0xffffffffL);
            info = new Info(false, false, false);
        } else if (spline instanceof CubicSpline.Multipoint<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> m) {
            Holder<DensityFunction> function = m.coordinate().function();
            int coordinate = node(function.value(), use);
            if (coordinate == NO) return NO;
            info = info(coordinate);
            int count = m.locations().length;
            long[] words = new long[3 + 3 * count];
            words[0] = 5;
            words[1] = coordinate;
            words[2] = count;
            for (int i = 0; i < count; i++) {
                int value = spline(m.values().get(i), use);
                if (value == NO) return NO;
                info = join(info, splines.get(value));
                words[3 + 3 * i] = Float.floatToRawIntBits(m.locations()[i]) & 0xffffffffL;
                words[4 + 3 * i] = Float.floatToRawIntBits(m.derivatives()[i]) & 0xffffffffL;
                words[5 + 3 * i] = value;
            }
            number = write(4, words);
        } else {
            unknown.merge(spline.getClass().getName(), 1, Integer::sum);
            return NO;
        }
        splines.put(number, info);
        return number;
    }

    private int normal(DensityFunction.NoiseHolder holder) {
        NormalNoise noise = holder.noise();
        if (noise == null || Foreign.in(noise.getClass(), PerlinNoise.class, ImprovedNoise.class)) return NO;
        Integer old = noises.get(noise);
        if (old != null) return old;
        NormalNoiseAccess n = (NormalNoiseAccess) noise;
        int number = write(2, 2, perlin(n.rustcore$first()), perlin(n.rustcore$second()), bits(n.rustcore$factor()));
        noises.put(noise, number);
        return number;
    }

    private int perlin(PerlinNoise noise) {
        Integer old = noises.get(noise);
        if (old != null) return old;
        PerlinNoiseAccess p = (PerlinNoiseAccess) noise;
        ImprovedNoise[] levels = p.rustcore$levels();
        DoubleList amplitudes = p.rustcore$amplitudes();
        long[] words = new long[4 + 2 * levels.length];
        words[0] = 1;
        words[1] = bits(p.rustcore$input());
        words[2] = bits(p.rustcore$value());
        words[3] = levels.length;
        for (int i = 0; i < levels.length; i++) {
            words[4 + 2 * i] = levels[i] == null ? -1 : improved(levels[i]);
            words[5 + 2 * i] = bits(amplitudes.getDouble(i));
        }
        int number = write(1, words);
        noises.put(noise, number);
        return number;
    }

    private int improved(ImprovedNoise noise) {
        long[] words = new long[36];
        words[1] = bits(noise.xo);
        words[2] = bits(noise.yo);
        words[3] = bits(noise.zo);
        byte[] p = ((ImprovedNoiseAccess) (Object) noise).rustcore$p();
        for (int i = 0; i < 256; i++) words[4 + i / 8] |= (p[i] & 255L) << i % 8 * 8;
        return write(0, words);
    }

    private int simplex(SimplexNoise noise) {
        long[] words = new long[33];
        words[0] = 3;
        int[] p = ((SimplexNoiseAccess) noise).rustcore$p();
        for (int i = 0; i < 256; i++) words[1 + i / 8] |= (p[i] & 255L) << i % 8 * 8;
        return write(3, words);
    }
}
