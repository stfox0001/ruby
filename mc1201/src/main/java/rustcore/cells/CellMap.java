package rustcore.cells;

/** Builds a chunk-aligned spatial BSP of cells by measured work, fixed for one wave.
 * Entities in cut bands wait for a later wave; whole chunk columns stay indivisible. */
public final class CellMap {
    public enum Refused { FEW, NO_CUT }

    public static final double DEFER = Double.parseDouble(System.getProperty(rustcore.RubyProperties.key("ruby.cells.price"), "0.5"));
    public static final double GAIN = Double.parseDouble(System.getProperty(rustcore.RubyProperties.key("ruby.cells.gain"), "0.15"));

    // BSP nodes: axis 0 cuts x, 1 cuts z; negative child indices are leaf cells (-child - 1).
    private final int[] axis, line, lo, hi;
    private int nodes;
    private final double[] x0, x1, z0, z1;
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

    /** Returns the cell index owning the given chunk. */
    public int owner(int chunkX, int chunkZ) {
        int node = nodes == 0 ? -1 : 0;
        while (node >= 0) node = (axis[node] == 0 ? chunkX : chunkZ) < line[node] ? lo[node] : hi[node];
        return -node - 1;
    }

    public int ownerAt(double x, double z) {
        return owner((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
    }

    /** Returns the distance from (x, z) to the nearest other cell boundary. */
    public double reach(double x, double z) {
        int c = ownerAt(x, z);
        return Math.max(0, Math.min(Math.min(x - x0[c], x1[c] - x), Math.min(z - z0[c], z1[c] - z)));
    }

    public int size(int cell) {
        return sizes[cell];
    }

    public double work(int cell) {
        return work[cell];
    }

    public String describe() {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < nodes; i++) out.append(axis[i] == 0 ? 'x' : 'z').append('=').append(line[i] * 16).append(' ');
        return out.toString().trim();
    }

    public static CellMap build(double[] xs, double[] zs, int n, int max, double band, int min, Refused[] why) {
        double[] ws = new double[n];
        java.util.Arrays.fill(ws, 1);
        return build(xs, zs, ws, n, max, band, min, why);
    }

    /** Builds up to {@code max} cells from entity positions and work weights, keeping at least
     * {@code min} band-free entities per cell, or returns null with the reason in {@code why[0]}. */
    public static CellMap build(double[] xs, double[] zs, double[] ws, int n, int max, double band, int min, Refused[] why) {
        return build(xs, zs, ws, n, max, band, min, DEFER, GAIN, why);
    }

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

    /** Returns the fraction of total work in the heaviest chunk column (upper bound on chunk-aligned speedup). */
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

    /** Recursively splits a chunk-bounded rectangle while a cut improves max(left, right) + defer * band. */
    private int split(double[] xs, double[] zs, double[] ws, int[] index, int from, int to, int xLo, int xHi, int zLo, int zHi, int budget, double band,
        int min, double defer, double gain, int[] cells, Scratch s) {
        int n = to - from;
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

    private static int below(double[] sorted, int n, double v) {
        int a = 0, b = n;
        while (a < b) {
            int m = (a + b) >>> 1;
            if (sorted[m] < v) a = m + 1;
            else b = m;
        }
        return a;
    }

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
