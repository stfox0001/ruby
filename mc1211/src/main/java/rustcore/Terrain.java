package rustcore;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiFunction;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseRouterData;
import net.minecraft.world.level.levelgen.blending.Blender;
import rustcore.TerrainProgram.Use;
import sun.misc.Unsafe;

/**
 * Gives chunks formulas that Rust calculates. Works for every dimension that uses the original noise generator, also those
 * of mods. The first chunks of a dimension and a few later ones run both and compare; after one difference the dimension
 * stays with Java.
 */
public final class Terrain {
    private static final Unsafe U = SettledFluids.UNSAFE;
    private static final int FIRST = 16, EVERY = 256, PATIENCE = 4096, TRIAL = 32;
    /** Formulas in Rust are freed only when the server stops. Far more than this per server only happens if a mod makes new ones again and again. */
    private static final int MOST = 256;

    private static volatile Mode mode = Mode.OFF;
    private static volatile Formulas[] all = {};
    private static final ThreadLocal<long[]> STARTS = ThreadLocal.withInitial(() -> new long[1]);
    private static volatile int made;
    private static long lastReport = System.nanoTime(), reported;
    /**
     * Programs in Rust that no new chunk gets any more, freed at the next server start (a client starts one per world): a
     * chunk task of the stopped server may still be running for a moment after the stop.
     */
    private static long[] retired = {};

    private Terrain() {}

    static void start() {
        synchronized (Terrain.class) {
            for (long handle : retired) NativeLib.terrainFree(handle);
            retired = new long[0];
        }
        use(Mode.feature("terrain"));
    }

    static void stop() {
        mode = Mode.OFF;
        synchronized (Terrain.class) {
            for (Formulas f : all) retire(f);
            all = new Formulas[0];
            made = 0;
        }
    }

    /** Holding the lock. */
    private static void retire(Formulas f) {
        if (f.handle == 0) return;
        retired = java.util.Arrays.copyOf(retired, retired.length + 1);
        retired[retired.length - 1] = f.handle;
    }

    static int use(Mode wanted) {
        report(true);
        if (wanted == Mode.JAVA) wanted = Mode.OFF;
        String problem = wanted == Mode.OFF ? null : U == null ? "no Unsafe" : NativeLib.load();
        if (problem != null) RustCore.LOG.warn("[ruby] no terrain in Rust: {}", problem);
        mode = problem == null ? wanted : Mode.OFF;
        RustCore.LOG.info("[ruby] terrain mode {}", mode);
        return mode == wanted ? 1 : 0;
    }

    /** The formulas that a new chunk uses in place of `router`. */
    public static NoiseRouter choose(NoiseRouter router, Blender blender, boolean whole) {
        Mode now = mode;
        if (now == Mode.OFF || blender != Blender.empty()) return router;
        Formulas f = find(router);
        if (f == null || f.wrong) return router;
        int chunk = f.chunks.getAndIncrement();
        // The default mode must cost what the pack costs without rustcore: it checks only a few chunks, the others get the
        // original formulas unchanged (N27).
        if (now == Mode.SHADOW) return chunk >= 0 && (chunk < FIRST || chunk % EVERY == 0) ? f.checking : router;
        if (f.finished.get() < FIRST && chunk >= 0 && chunk < PATIENCE || chunk % EVERY == 0) return f.checking;
        return f.rust(chunk, whole) ? f.fast : router;
    }

    /** The formulas that a chunk was given, and its time so far. */
    public interface Timed {
        NoiseRouter rustcore$original();

        NoiseRouter rustcore$used();

        long rustcore$add(long nanos);
    }

    public static void begin() {
        if (mode == Mode.RUST) STARTS.get()[0] = System.nanoTime();
    }

    public static void end(ChunkAccess chunk, boolean last) {
        if (mode != Mode.RUST) return;
        long start = STARTS.get()[0];
        STARTS.get()[0] = 0;
        if (start == 0 || !(chunk.getOrCreateNoiseChunk(c -> null) instanceof Timed t)) return;
        long nanos = t.rustcore$add(System.nanoTime() - start);
        NoiseRouter used = t.rustcore$used();
        if (!last || used == null) return;
        for (Formulas f : all) {
            if (f.wrong || f.fast == null) continue;
            if (f.fast == used) f.sample(1, nanos);
            else if (f.router.get() == used && t.rustcore$original() == used) f.sample(0, nanos);
        }
    }

    /** A whole chunk has run all formulas of `used`. */
    public static void finished(NoiseRouter used) {
        for (Formulas f : all) if (f.checking == used && used != null) {
            f.finished.incrementAndGet();
        }
    }

    private static Formulas find(NoiseRouter router) {
        for (Formulas f : all) if (f.router.get() == router) return f.fast == null ? null : f;
        if (made >= MOST) return null;
        synchronized (Terrain.class) {
            for (Formulas f : all) if (f.router.get() == router) return f.fast == null ? null : f;
            if (made >= MOST) return null;
            if (++made == MOST) RustCore.LOG.warn("[ruby] too many dimensions were made, new ones stay in Java");
            Formulas f = new Formulas(router);
            Formulas[] more = new Formulas[all.length + 1];
            int count = 0;
            for (Formulas old : all) {
                if (old.router.get() != null) more[count++] = old;
                else retire(old);
            }
            more[count++] = f;
            all = java.util.Arrays.copyOf(more, count);
            return f.fast == null ? null : f;
        }
    }

    static void report(boolean now) {
        long time = System.nanoTime();
        if (!now && time - lastReport < 60_000_000_000L) return;
        lastReport = time;
        long chunks = 0;
        for (Formulas f : all) chunks += f.chunks.get();
        if (chunks == reported) return;
        reported = chunks;
        for (Formulas f : all) if (f.chunks.get() > 0) RustCore.LOG.info("[ruby] terrain {}", f);
    }

    /** The formulas of one dimension. */
    static final class Formulas {
        final WeakReference<NoiseRouter> router;
        final AtomicInteger chunks = new AtomicInteger(), finished = new AtomicInteger();
        private final LongAdder compared = new LongAdder(), different = new LongAdder(), rustNanos = new LongAdder(), javaNanos = new LongAdder();
        /** Average time of whole chunks, with the formulas of the original and with those in Rust. */
        private final double[] average = new double[2];
        private final int[] samples = new int[2];
        private volatile boolean javaFaster;
        final int number = made;
        TerrainProgram program;
        long handle;
        NoiseRouter fast, checking;
        volatile boolean wrong;

        Formulas(NoiseRouter router) {
            this.router = new WeakReference<>(router);
            long start = System.nanoTime();
            try {
                if (Foreign.in(copied())) {
                    RustCore.LOG.info("[ruby] terrain {} stays in Java: a mod changes a class whose behaviour Rust copies", number);
                    return;
                }
                if (new Once().shared(router)) {
                    RustCore.LOG.info("[ruby] terrain {} stays in Java: a cache_once is shared by blocks and corners", number);
                    return;
                }
                program = new TerrainProgram();
                program.fillers(router);
                NoiseRouter quick = new Builder(this, false).router(router), both = new Builder(this, true).router(router);
                long[] words = program.words();
                if (words.length == 0) return;
                long copy = U.allocateMemory(8L * words.length);
                U.copyMemory(words, Unsafe.ARRAY_LONG_BASE_OFFSET, null, copy, 8L * words.length);
                handle = NativeLib.terrainLoad(copy, words.length);
                U.freeMemory(copy);
                if (handle == 0) {
                    RustCore.LOG.warn("[ruby] terrain {} refused by Rust", number);
                    return;
                }
                fast = quick;
                checking = both;
                RustCore.LOG.info("[ruby] terrain {}: {} steps in Rust, left in Java: {}, {} ms", number, program.size(), program.unknown, (System.nanoTime() - start) / 1_000_000);
            } catch (Throwable e) {
                RustCore.LOG.error("[ruby] terrain {} stays in Java", number, e);
            }
        }

        /**
         * Classes that the translation copies besides the formulas themselves: the chunk and its caches (flat_cache, cache_2d,
         * cache_once; a RustDensity also hides its parts from NoiseChunk.wrap), noise holders, the rarity tables of
         * weird_scaled_sampler and their mapper, Mth, registry references, the spline coordinate (op 37 reads it as
         * Coordinate.apply does) and point, the gradients of SimplexNoise that ImprovedNoise uses, and the blender a chunk
         * without old terrain has (blend_density). The formula types themselves, CubicSpline and the noises are checked
         * where TerrainProgram translates them.
         */
        private static Class<?>[] copied() {
            java.util.List<Class<?>> all = new java.util.ArrayList<>(java.util.List.of(NoiseChunk.class, DensityFunction.NoiseHolder.class, Mth.class,
                DensityFunctions.HolderHolder.class, DensityFunctions.Spline.Coordinate.class, DensityFunctions.Spline.Point.class,
                DensityFunctions.WeirdScaledSampler.RarityValueMapper.class, net.minecraft.world.level.levelgen.synth.SimplexNoise.class, Blender.empty().getClass()));
            all.addAll(java.util.List.of(NoiseChunk.class.getDeclaredClasses()));
            all.addAll(java.util.List.of(NoiseRouterData.class.getDeclaredClasses()));
            return all.toArray(new Class<?>[0]);
        }

        void compare(RustDensity f, double mine, double right, int x, int y, int z) {
            compared.increment();
            if (mine == right || mine != mine && right != right) return;
            different.increment();
            if (wrong) return;
            wrong = true;
            RustCore.LOG.error("[ruby] terrain {} differs at {} {} {}: Rust {} original {} in {}", number, x, y, z, mine, right, f);
        }

        /** A Rust error: these formulas go back to Java for new chunks, logged once. */
        void failed(RustDensity f, String what) {
            if (wrong) return;
            wrong = true;
            RustCore.LOG.error("[ruby] terrain {}: Rust error {} in {}; the original formulas are used", number, what, f);
        }

        void time(long rust, long java) {
            rustNanos.add(rust);
            javaNanos.add(java);
        }

        synchronized void sample(int kind, double nanos) {
            int count = ++samples[kind];
            // One chunk that had to wait for a core says nothing about the formulas.
            if (count > 8) nanos = Math.min(nanos, 3 * average[kind]);
            average[kind] += (nanos - average[kind]) / Math.min(count, 24);
            if (samples[0] < TRIAL || samples[1] < TRIAL) return;
            boolean now = average[1] > average[0] * (javaFaster ? 0.95 : 1);
            if (now != javaFaster) RustCore.LOG.info("[ruby] terrain {}: {} is faster now, ms per chunk: Java {}, Rust {}", number, now ? "Java" : "Rust", average[0] / 1e6, average[1] / 1e6);
            javaFaster = now;
        }

        /** Whether the next chunk uses Rust. Now and then the slower side gets one, because Java gets faster while it runs. */
        boolean rust(int chunk, boolean whole) {
            if (!whole) return !javaFaster;
            if (samples[0] < TRIAL || samples[1] < TRIAL) return (chunk & 1) == 0;
            return javaFaster == (chunk % 64 == 1);
        }

        @Override
        public String toString() {
            return number + (wrong ? " (off)" : "") + ": chunks " + chunks + ", compared " + compared + ", different " + different + String.format(", ms per chunk Java %.1f Rust %.1f%s", average[0] / 1e6, average[1] / 1e6, javaFaster ? " (Java is used)" : "") + ", filling Rust " + rustNanos.sum() / 1_000_000 + " ms, Java " + javaNanos.sum() / 1_000_000 + " ms";
        }
    }

    /**
     * A checking RustDensity runs its original, and a fast one runs it after a Rust error, so a leaf is only shared by equal
     * originals: one node can stand for originals with and without cache_once (CacheOnce is transparent outside the cell part).
     */
    private record Leaf(int node, boolean cell, double min, double max, DensityFunction original) {}

    /**
     * The original keeps one copy of equal cache_once. Asked for all blocks of a cell, it may return the value that a corner or
     * an ore vein left in it. Formulas that depend on this stay in Java.
     */
    private static final class Once {
        private final Map<Use, Map<DensityFunction, Boolean>> seen = new java.util.EnumMap<>(Use.class);
        private final Set<DensityFunction> cell = new HashSet<>(), other = new HashSet<>();

        boolean shared(NoiseRouter r) {
            for (Use use : Use.values()) seen.put(use, new IdentityHashMap<>());
            visit(r.finalDensity(), Use.CELL);
            if (cell.isEmpty()) return false;
            for (DensityFunction f : new DensityFunction[] {r.barrierNoise(), r.preliminarySurfaceLevel(), r.veinToggle(), r.veinRidged(), r.veinGap()}) visit(f, Use.SINGLE);
            return !Collections.disjoint(cell, other);
        }

        private DensityFunction visit(DensityFunction f, Use use) {
            if (seen.get(use).put(f, true) != null) return f;
            if (f instanceof DensityFunctions.Marker m) {
                if (m.type() == DensityFunctions.Marker.Type.FlatCache) return f;
                if (m.type() == DensityFunctions.Marker.Type.CacheOnce) (use == Use.CELL ? cell : other).add(m.wrapped().mapAll(p -> p instanceof DensityFunctions.HolderHolder h ? h.function().value() : p));
            }
            if (f.getClass().getName().startsWith("net.minecraft.")) Builder.rebuild(f, use, this::visit);
            else f.mapAll(part -> part.getClass() == f.getClass() ? part : visit(part, use));
            return f;
        }
    }

    /** Puts formulas in Rust in place of the largest parts that can be translated. */
    private static final class Builder {
        private final Formulas formulas;
        private final TerrainProgram program;
        private final boolean check;
        private final Map<Leaf, RustDensity> leaves = new java.util.HashMap<>();
        private final Map<Use, Map<DensityFunction, DensityFunction>> done = new java.util.EnumMap<>(Use.class);

        Builder(Formulas formulas, boolean check) {
            this.formulas = formulas;
            this.program = formulas.program;
            this.check = check;
            for (Use use : Use.values()) done.put(use, new IdentityHashMap<>());
        }

        NoiseRouter router(NoiseRouter r) {
            for (DensityFunction f : new DensityFunction[] {r.barrierNoise(), r.fluidLevelFloodednessNoise(), r.fluidLevelSpreadNoise(), r.lavaNoise(),
                r.temperature(), r.vegetation(), r.continents(), r.erosion(), r.depth(), r.ridges(),
                r.preliminarySurfaceLevel(), r.finalDensity(), r.veinToggle(), r.veinRidged(), r.veinGap()}) findForeign(f);
            NoiseRouter result = new NoiseRouter(single(r.barrierNoise()), single(r.fluidLevelFloodednessNoise()), single(r.fluidLevelSpreadNoise()), single(r.lavaNoise()),
                single(r.temperature()), single(r.vegetation()), single(r.continents()), single(r.erosion()), single(r.depth()), single(r.ridges()),
                single(r.preliminarySurfaceLevel()), replace(r.finalDensity(), Use.CELL), single(r.veinToggle()), single(r.veinRidged()), single(r.veinGap()));
            if (!check) {
                for (DensityFunction f : new DensityFunction[] {result.barrierNoise(), result.fluidLevelFloodednessNoise(), result.fluidLevelSpreadNoise(), result.lavaNoise(),
                    result.temperature(), result.vegetation(), result.continents(), result.erosion(), result.depth(), result.ridges(),
                    result.preliminarySurfaceLevel(), result.finalDensity(), result.veinToggle(), result.veinRidged(), result.veinGap()}) eager(f, false);
                for (RustDensity leaf : leaves.values()) leaf.eager = eager.contains(leaf) || caches(leaf.original);
            }
            return result;
        }

        /**
         * Whether f holds a cache_2d or cache_once. A chunk must make those when vanilla makes them (while it wraps the router),
         * so that they share the state vanilla gives them: a Cache2D made later answers 0.0 at its start column (1875066, 1875066),
         * and a CacheOnce made later has its own counters. Their wrappers calculate nothing when made, so wrapping early is cheap.
         */
        private static boolean caches(DensityFunction f) {
            boolean[] found = {false};
            f.mapAll(g -> {
                if (g instanceof DensityFunctions.Marker m && (m.type() == DensityFunctions.Marker.Type.Cache2D || m.type() == DensityFunctions.Marker.Type.CacheOnce)) found[0] = true;
                return g;
            });
            return found[0];
        }

        /** Leaves under a flat_cache that stays in Java: the chunk computes them while it is still wrapping (equal copies count). */
        private final Set<DensityFunction> eager = new HashSet<>();
        private final Set<DensityFunction> seenFlat = Collections.newSetFromMap(new IdentityHashMap<>()), seenOther = Collections.newSetFromMap(new IdentityHashMap<>());

        private DensityFunction eager(DensityFunction f, boolean flat) {
            if (!(flat ? seenFlat : seenOther).add(f)) return f;
            if (f instanceof RustDensity) {
                if (flat) eager.add(f);
                return f;
            }
            boolean inside = flat || f instanceof DensityFunctions.Marker m && m.type() == DensityFunctions.Marker.Type.FlatCache;
            rebuild(f, Use.SINGLE, (part, use) -> eager(part, inside));
            return f;
        }

        private DensityFunction single(DensityFunction f) {
            return replace(f, Use.SINGLE);
        }

        private DensityFunction replace(DensityFunction f, Use use) {
            DensityFunction old = done.get(use).get(f);
            if (old != null) return old;
            DensityFunction result = replaceNew(f, use);
            done.get(use).put(f, result);
            return result;
        }

        private DensityFunction replaceNew(DensityFunction f, Use use) {
            if (f instanceof RustDensity) return f;
            // One NoiseChunk cache serves all equal markers; a marker that a type of a mod also holds stays whole in Java.
            if (f instanceof DensityFunctions.Marker && foreign.contains(copy(f))) return f;
            int node = program.node(f, use);
            if (node < 0) return mod(f) ? f : rebuild(f, use, this::replace);
            if (!program.heavy(node)) return f;
            if (holdsForeign(f)) return rebuild(f, use, this::replace);
            return leaves.computeIfAbsent(new Leaf(node, use == Use.CELL, f.minValue(), f.maxValue(), f), l -> new RustDensity(formulas, node, f, check, l.cell));
        }

        /**
         * A type of a mod stays as it is, with all its parts (N26): its parts are only reachable through mapAll, which gives
         * copies from the inside out, so replacing them made leaves inside of leaves, and fast leaves that kept this builder as
         * the visitor of their chunk. Nothing in Rust can share a NoiseChunk cache with the parts it hides.
         */
        private static boolean mod(DensityFunction f) {
            return !f.getClass().getName().startsWith("net.minecraft.");
        }

        /** Markers under types of mods, as mapAll copies (equal to the copies NoiseChunk.wrap compares). */
        private final Set<DensityFunction> foreign = new HashSet<>();

        private static DensityFunction copy(DensityFunction f) {
            return f.mapAll(g -> g);
        }

        private final Set<DensityFunction> walked = Collections.newSetFromMap(new IdentityHashMap<>());

        /**
         * Walks the formula itself (a type of a mod need not hand itself to visitors) and collects the markers below every type
         * of a mod through its mapAll.
         */
        private void findForeign(DensityFunction f) {
            if (!walked.add(f)) return;
            if (f instanceof RustDensity) return;
            if (mod(f)) {
                f.mapAll(h -> {
                    if (h instanceof DensityFunctions.Marker) foreign.add(h);
                    return h;
                });
                return;
            }
            rebuild(f, Use.SINGLE, (part, use) -> {
                findForeign(part);
                return part;
            });
        }

        private final Map<DensityFunction, Boolean> holds = new IdentityHashMap<>();

        /** Whether f holds a marker that a type of a mod also holds; once per node. */
        private boolean holdsForeign(DensityFunction f) {
            if (foreign.isEmpty()) return false;
            Boolean known = holds.get(f);
            if (known != null) return known;
            boolean[] found = {f instanceof DensityFunctions.Marker && foreign.contains(copy(f))};
            if (mod(f)) found[0] = true;
            else if (!found[0]) rebuild(f, Use.SINGLE, (part, use) -> {
                if (!found[0] && holdsForeign(part)) found[0] = true;
                return part;
            });
            holds.put(f, found[0]);
            return found[0];
        }

        /** The same formula with other parts. */
        static DensityFunction rebuild(DensityFunction f, Use use, BiFunction<DensityFunction, Use, DensityFunction> replace) {
            if (f instanceof DensityFunctions.HolderHolder h) return replace.apply(h.function().value(), use);
            if (f instanceof DensityFunctions.FindTopSurface surface) {
                return DensityFunctions.findTopSurface(replace.apply(surface.density(), Use.SINGLE),
                    replace.apply(surface.upperBound(), Use.SINGLE), surface.lowerBound(), surface.cellHeight());
            }
            if (f instanceof DensityFunctions.Marker m) {
                Use inside = switch (m.type()) {
                    case Interpolated -> Use.CORNERS;
                    case FlatCache -> Use.SINGLE;
                    case CacheAllInCell -> Use.CELL;
                    // One NoiseChunk.Cache2D serves all equal markers, so the part must become the same object in every
                    // use; CELL keeps any cache_once in it as the original, which is right wherever it is asked.
                    case Cache2D -> Use.CELL;
                    default -> use;
                };
                return new DensityFunctions.Marker(m.type(), replace.apply(m.wrapped(), inside));
            }
            if (f instanceof DensityFunctions.Ap2 t) return DensityFunctions.TwoArgumentSimpleFunction.create(t.type(), replace.apply(t.argument1(), use), replace.apply(t.argument2(), use));
            if (f instanceof DensityFunctions.MulOrAdd m) return new DensityFunctions.MulOrAdd(m.specificType(), replace.apply(m.input(), use), m.minValue(), m.maxValue(), m.argument());
            if (f instanceof DensityFunctions.Mapped m) return DensityFunctions.Mapped.create(m.type(), replace.apply(m.input(), use));
            if (f instanceof DensityFunctions.Clamp c) return new DensityFunctions.Clamp(replace.apply(c.input(), use), c.minValue(), c.maxValue());
            if (f instanceof DensityFunctions.BlendDensity b) return new DensityFunctions.BlendDensity(replace.apply(b.input(), use));
            if (f instanceof DensityFunctions.RangeChoice r) {
                return new DensityFunctions.RangeChoice(replace.apply(r.input(), use), r.minInclusive(), r.maxExclusive(), replace.apply(r.whenInRange(), use), replace.apply(r.whenOutOfRange(), use));
            }
            if (f instanceof DensityFunctions.ShiftedNoise s) {
                return new DensityFunctions.ShiftedNoise(replace.apply(s.shiftX(), use), replace.apply(s.shiftY(), use), replace.apply(s.shiftZ(), use), s.xzScale(), s.yScale(), s.noise());
            }
            if (f instanceof DensityFunctions.WeirdScaledSampler w) return new DensityFunctions.WeirdScaledSampler(replace.apply(w.input(), use), w.noise(), w.rarityValueMapper());
            if (f instanceof DensityFunctions.Spline s) {
                return new DensityFunctions.Spline(s.spline().mapAll(c -> new DensityFunctions.Spline.Coordinate(new Holder.Direct<>(replace.apply(c.function().value(), use)))));
            }
            // A type of a mod, or one without parts. Mods show their parts to visitors, from the inside out.
            return f.mapAll(part -> part.getClass() == f.getClass() ? part : replace.apply(part, Use.CELL));
        }
    }
}
