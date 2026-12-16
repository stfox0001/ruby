package rustcore.cells;

/**
 * Cuts the plane of one level into rectangles of whole chunks, one per cell. Built anew for every wave from the positions of the entities
 * that wave ticks, and fixed while it runs, so owners never change under a reader. The cuts are k-d cuts along chunk borders: each one
 * goes where it leaves the halves about equal in work and puts little work into the band beside it.
 *
 * <p>Work is the measured tick time of each entity (see {@code Owned.rustcore$cost}), not the number of entities: a zombie that walks to a
 * player and hits it costs many times more than one that stands far away. Every entity still counts once for {@code min}.
 *
 * <p>Every position belongs to exactly one cell, loaded or not, near the entities or far away: the outer cells reach to infinity.
 * An entity is ticked in its cell only if it stands at least {@code band} blocks from every cut; the others wait for the next wave.
 *
 * <p>What cannot be cut: one chunk column (16 x 16 blocks, all heights) is the smallest cell. Its entities share entity sections, and in a
 * dense horde they push and hit each other every tick, so two threads in one chunk would stop each other on almost every entity. The
 * heaviest chunk is therefore a floor for the longest cell; {@link #densest} measures it.
 */
public final class CellMap {
    /** Why no map was made. */
    public enum Refused { FEW, NO_CUT }

    /** Share of its time an entity pushed into a band costs: it is ticked in a later wave, also on several threads, or at the end. */
    public static final double DEFER = Double.parseDouble(System.getProperty(rustcore.RubyProperties.key("ruby.cells.price"), "0.5"));
    /** A cut must save at least this share of the time of its part, or the part stays whole. */
    public static final double GAIN = Double.parseDouble(System.getProperty(rustcore.RubyProperties.key("ruby.cells.gain"), "0.15"));

    // Nodes of the tree. axis 0 cuts x, 1 cuts z; chunks below the line go to lo. A child below 0 is the leaf of cell -child - 1.
    private final int[] axis, line, lo, hi;
    private int nodes;
    /** Leaf rectangles in blocks; infinite at the outside. */
    private final double[] x0, x1, z0, z1;
    /** Entities given to each cell when the map was made, and their work. */
    final int[] sizes;
    final double[] work;
    public final int count;

    private CellMap(int max) {
        axis = new int[max];
        line = new int[max];
        lo = new int[max];
        hi = new int[max];
        x0 = new double[max];
        x1 = new double[max];
        z0 = new double[max];
        z1 = new double[max];
        sizes = new int[max];
        work = new double[max];
        count = 0;
    }

    private CellMap(CellMap built, int count) {
        axis = built.axis;
        line = built.line;
        lo = built.lo;
        hi = built.hi;
        nodes = built.nodes;
        x0 = built.x0;
        x1 = built.x1;
        z0 = built.z0;
        z1 = built.z1;
        sizes = built.sizes;
        work = built.work;
        this.count = count;
    }

    /** The cell of a chunk. */
    public int owner(int chunkX, int chunkZ) {
        int node = nodes == 0 ? -1 : 0;
        while (node >= 0) node = (axis[node] == 0 ? chunkX : chunkZ) < line[node] ? lo[node] : hi[node];
        return -node - 1;
    }

    public int ownerAt(double x, double z) {
        return owner((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
    }

    /** How far it is from this position to the land of another cell. Everything closer belongs to the same cell. */
    public double reach(double x, double z) {
        int c = ownerAt(x, z);
        return Math.max(0, Math.min(Math.min(x - x0[c], x1[c] - x), Math.min(z - z0[c], z1[c] - z)));
    }

    /** Entities and work given to a cell when the map was made. */
    public int size(int cell) {
        return sizes[cell];
    }

    public double work(int cell) {
        return work[cell];
    }

    /** Cuts once per cut line, for the report. */
    public String describe() {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < nodes; i++) out.append(axis[i] == 0 ? 'x' : 'z').append('=').append(line[i] * 16).append(' ');
        return out.toString().trim();
    }

    /** The same with equal work for every entity. */
    public static CellMap build(double[] xs, double[] zs, int n, int max, double band, int min, Refused[] why) {
        double[] ws = new double[n];
        java.util.Arrays.fill(ws, 1);
        return build(xs, zs, ws, n, max, band, min, why);
    }

    /**
     * Makes at most {@code max} cells from the positions xs, zs (blocks) with the work ws (any unit, above 0). Every cell must keep at least
     * {@code min} entities away from the bands. Returns null and puts the reason into {@code why[0]} when not even two cells come out.
     */
    public static CellMap build(double[] xs, double[] zs, double[] ws, int n, int max, double band, int min, Refused[] why) {
        return build(xs, zs, ws, n, max, band, min, DEFER, GAIN, why);
    }

    /** The same with another price for the work pushed into a band and another least gain of a cut. */
    public static CellMap build(double[] xs, double[] zs, double[] ws, int n, int max, double band, int min, double defer, double gain, Refused[] why) {
        if (n < 2 * min || max < 2) {
            why[0] = Refused.FEW;
            return null;
        }
        CellMap map = new CellMap(2 * max);
        int[] index = new int[n];
        for (int i = 0; i < n; i++) index[i] = i;
        int[] cells = {0};
        Scratch scratch = new Scratch(n);
        map.split(xs, zs, ws, index, 0, n, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, max, band, min, defer, gain, cells, scratch);
        if (cells[0] < 2) {
            why[0] = Refused.NO_CUT;
            return null;
        }
        return new CellMap(map, cells[0]);
    }

    /**
     * Share of all work that stands in the heaviest chunk column, 0 to 1. One chunk is never cut, so with all cells on their own threads the
     * longest cell takes at least this share and the wave can use at most 1 / share threads.
     */
    public static double densest(double[] xs, double[] zs, double[] ws, int n) {
        if (n == 0) return 0;
        long[] keys = new long[n];
        int[] order = new int[n];
        for (int i = 0; i < n; i++) {
            keys[i] = (long) ((int) Math.floor(xs[i]) >> 4) << 32 | (((int) Math.floor(zs[i]) >> 4) & 0xFFFFFFFFL);
            order[i] = i;
        }
        sortByKey(order, n, keys, new int[n]);
        double total = 0, best = 0, run = 0;
        for (int i = 0; i < n; i++) {
            double w = ws[order[i]];
            total += w;
            run = i > 0 && keys[order[i]] == keys[order[i - 1]] ? run + w : w;
            best = Math.max(best, run);
        }
        return total > 0 ? best / total : 0;
    }

    /** Chunk columns that hold at least one of the positions. */
    public static int chunks(double[] xs, double[] zs, int n) {
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        for (int i = 0; i < n; i++) seen.add((long) ((int) Math.floor(xs[i]) >> 4) << 32 | (((int) Math.floor(zs[i]) >> 4) & 0xFFFFFFFFL));
        return seen.size();
    }

    private static final class Scratch {
        final int[] ids, tmp;
        final double[] at, prefix;
        final int[] counted;

        Scratch(int n) {
            ids = new int[n];
            tmp = new int[n];
            at = new double[n];
            prefix = new double[n + 1];
            counted = new int[n + 1];
        }
    }

    /**
     * Returns the node: 0 or more for a cut, below 0 for a leaf. Chunk bounds are [xLo, xHi) and [zLo, zHi); MIN and MAX mean open.
     * A cut is taken when it shortens this part of the wave: the heavier half runs at the same time as the lighter one, and every
     * entity it pushes into a band costs DEFER of its work in a later wave. Only entities clear of all edges of this part count.
     */
    private int split(double[] xs, double[] zs, double[] ws, int[] index, int from, int to, int xLo, int xHi, int zLo, int zHi, int budget, double band,
        int min, double defer, double gain, int[] cells, Scratch s) {
        int n = to - from;
        // Clear of the edges this part has already.
        double ex0 = xLo == Integer.MIN_VALUE ? Double.NEGATIVE_INFINITY : xLo * 16.0 + band, ex1 = xHi == Integer.MAX_VALUE ? Double.POSITIVE_INFINITY : xHi * 16.0 - band;
        double ez0 = zLo == Integer.MIN_VALUE ? Double.NEGATIVE_INFINITY : zLo * 16.0 + band, ez1 = zHi == Integer.MAX_VALUE ? Double.POSITIVE_INFINITY : zHi * 16.0 - band;
        int clear = 0;
        double clearWork = 0, partWork = 0;
        for (int i = from; i < to; i++) {
            int e = index[i];
            double x = xs[e], z = zs[e];
            partWork += ws[e];
            if (x >= ex0 && x < ex1 && z >= ez0 && z < ez1) {
                s.ids[clear++] = e;
                clearWork += ws[e];
            }
        }
        int bestAxis = -1, bestLine = 0;
        double bestCost = clearWork * (1 - gain);
        if (budget >= 2 && clear >= 2 * min) {
            for (int a = 0; a < 2; a++) {
                double[] p = a == 0 ? xs : zs;
                sortByCoordinate(s.ids, clear, p, s.tmp);
                s.prefix[0] = 0;
                for (int i = 0; i < clear; i++) {
                    s.at[i] = p[s.ids[i]];
                    s.prefix[i + 1] = s.prefix[i] + ws[s.ids[i]];
                }
                int cLo = a == 0 ? xLo : zLo, cHi = a == 0 ? xHi : zHi;
                int first = (int) Math.ceil(s.at[0] / 16), last = (int) Math.floor(s.at[clear - 1] / 16);
                if (cLo != Integer.MIN_VALUE) first = Math.max(first, cLo + 1);
                if (cHi != Integer.MAX_VALUE) last = Math.min(last, cHi - 1);
                for (int l = first; l <= last; l++) {
                    double b = l * 16.0;
                    int left = below(s.at, clear, b - band), rightFrom = below(s.at, clear, b + band), right = clear - rightFrom;
                    if (left < min || right < min) continue;
                    double leftWork = s.prefix[left], rightWork = clearWork - s.prefix[rightFrom], bandWork = s.prefix[rightFrom] - s.prefix[left];
                    double cost = Math.max(leftWork, rightWork) + defer * bandWork;
                    if (cost < bestCost) {
                        bestCost = cost;
                        bestAxis = a;
                        bestLine = l;
                    }
                }
            }
        }
        if (bestAxis < 0) {
            int c = cells[0]++;
            x0[c] = xLo == Integer.MIN_VALUE ? Double.NEGATIVE_INFINITY : xLo * 16.0;
            x1[c] = xHi == Integer.MAX_VALUE ? Double.POSITIVE_INFINITY : xHi * 16.0;
            z0[c] = zLo == Integer.MIN_VALUE ? Double.NEGATIVE_INFINITY : zLo * 16.0;
            z1[c] = zHi == Integer.MAX_VALUE ? Double.POSITIVE_INFINITY : zHi * 16.0;
            sizes[c] = n;
            work[c] = partWork;
            return -c - 1;
        }
        // Entities below the line to the front.
        double[] p = bestAxis == 0 ? xs : zs;
        double b = bestLine * 16.0, lowerWork = 0;
        int mid = from;
        for (int i = from; i < to; i++) {
            if (p[index[i]] < b) {
                lowerWork += ws[index[i]];
                int t = index[i];
                index[i] = index[mid];
                index[mid++] = t;
            }
        }
        int node = nodes++;
        axis[node] = bestAxis;
        line[node] = bestLine;
        // Threads for each half by its work.
        int lower = Math.max(1, (int) Math.round(budget * (partWork > 0 ? lowerWork / partWork : (double) (mid - from) / n)));
        lower = Math.min(lower, budget - 1);
        if (bestAxis == 0) {
            lo[node] = split(xs, zs, ws, index, from, mid, xLo, bestLine, zLo, zHi, lower, band, min, defer, gain, cells, s);
            hi[node] = split(xs, zs, ws, index, mid, to, bestLine, xHi, zLo, zHi, budget - lower, band, min, defer, gain, cells, s);
        } else {
            lo[node] = split(xs, zs, ws, index, from, mid, xLo, xHi, zLo, bestLine, lower, band, min, defer, gain, cells, s);
            hi[node] = split(xs, zs, ws, index, mid, to, xLo, xHi, bestLine, zHi, budget - lower, band, min, defer, gain, cells, s);
        }
        return node;
    }

    /** How many of the sorted values are below v. */
    private static int below(double[] sorted, int n, double v) {
        int a = 0, b = n;
        while (a < b) {
            int m = (a + b) >>> 1;
            if (sorted[m] < v) a = m + 1;
            else b = m;
        }
        return a;
    }

    /** Stable merge sort of ids[0, n) by key[id]. */
    private static void sortByCoordinate(int[] ids, int n, double[] key, int[] tmp) {
        for (int width = 1; width < n; width <<= 1) {
            for (int lo = 0; lo < n - width; lo += 2 * width) {
                int mid = lo + width, hi = Math.min(lo + 2 * width, n), i = lo, j = mid, k = lo;
                if (key[ids[mid - 1]] <= key[ids[mid]]) continue;
                while (i < mid && j < hi) tmp[k++] = key[ids[j]] < key[ids[i]] ? ids[j++] : ids[i++];
                while (i < mid) tmp[k++] = ids[i++];
                while (j < hi) tmp[k++] = ids[j++];
                System.arraycopy(tmp, lo, ids, lo, hi - lo);
            }
        }
    }

    private static void sortByKey(int[] ids, int n, long[] key, int[] tmp) {
        for (int width = 1; width < n; width <<= 1) {
            for (int lo = 0; lo < n - width; lo += 2 * width) {
                int mid = lo + width, hi = Math.min(lo + 2 * width, n), i = lo, j = mid, k = lo;
                if (key[ids[mid - 1]] <= key[ids[mid]]) continue;
                while (i < mid && j < hi) tmp[k++] = key[ids[j]] < key[ids[i]] ? ids[j++] : ids[i++];
                while (i < mid) tmp[k++] = ids[i++];
                while (j < hi) tmp[k++] = ids[j++];
                System.arraycopy(tmp, lo, ids, lo, hi - lo);
            }
        }
    }
}
