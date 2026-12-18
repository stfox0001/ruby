package rustcore.cells;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Estimates whole-tick cost on copied position and timing arrays: sum each wave's longest cell and fixed cost, plus the serial remainder.
 * Score early and late waves separately because their deferred work is different. Never read game objects from the planning thread. */
public final class Plan {
    static final double[] PRICES = {0.25, 0.5, 1, 2, 4};
    static final double[] LATE_PRICES = {0.1, 0.25, 0.5, 1};
    static final double[] GAINS = {CellMap.GAIN, 0.05}, LATE_GAINS = {CellMap.GAIN, 0};
    static final int EVERY = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.planEvery"), 20);
    static final double WAVE_COST = 600_000;
    private static final double BETTER = 0.95;
    static final boolean ON = !"off".equals(System.getProperty(rustcore.RubyProperties.key("ruby.cells.plan"), "on"));

    private static final ExecutorService THREAD = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ruby cell plan");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    /** Active wave settings; replaced atomically so each tick reads a consistent choice. */
    private static volatile Choice choice = new Choice(CellMap.DEFER, CellMap.DEFER, CellMap.GAIN, CellMap.GAIN);
    private static volatile double[] lastPlay = new double[0];
    private static volatile long plays;

    private Plan() {}

    public static final class Guess {
        public double wall;
        public double waves;
        public double rest;
        public int waveCount;
        public double total;
    }

    public record Choice(double price, double latePrice, double gain, double lateGain) {
        public double price(int wave) {
            return wave == 0 ? price : latePrice;
        }

        public double gain(int wave) {
            return wave == 0 ? gain : lateGain;
        }
    }

    private static final Choice FIXED = new Choice(CellMap.DEFER, CellMap.DEFER, CellMap.GAIN, CellMap.GAIN);

    public static Choice choice() {
        return ON ? choice : FIXED;
    }

    public static double price() {
        return choice().price;
    }

    /** Server thread: copies entity positions/weights every EVERY ticks for background planning. */
    public static void offer(long tick, double[] xs, double[] zs, double[] ws, int n, int max, double band, int min, int minLate, int waves) {
        if (!ON || tick % EVERY != 0 || !BUSY.compareAndSet(false, true)) return;
        double[] x = java.util.Arrays.copyOf(xs, n), z = java.util.Arrays.copyOf(zs, n), w = java.util.Arrays.copyOf(ws, n);
        try {
            THREAD.execute(() -> {
                try {
                    choose(x, z, w, n, max, band, min, minLate, waves);
                } catch (Throwable e) {
                    Cells.LOG.warn("[ruby] cells plan failed, the choice stays {}", choice, e);
                } finally {
                    BUSY.set(false);
                }
            });
        } catch (RuntimeException e) {
            BUSY.set(false);
        }
    }

    /** Evaluates all price/gain combinations and updates the active choice if significantly faster. */
    public static double choose(double[] xs, double[] zs, double[] ws, int n, int max, double band, int min, int minLate, int waves) {
        double[] play = new double[PRICES.length];
        java.util.Arrays.fill(play, Double.POSITIVE_INFINITY);
        Choice now = choice, best = now;
        double nowWall = Double.POSITIVE_INFINITY, bestWall = Double.POSITIVE_INFINITY;
        for (int i = 0; i < PRICES.length; i++) {
            for (double late : LATE_PRICES) {
                for (double gain : GAINS) {
                    for (double lateGain : LATE_GAINS) {
                        Guess g = predict(xs, zs, ws, n, max, band, min, minLate, waves, PRICES[i], late, gain, lateGain, WAVE_COST);
                        play[i] = Math.min(play[i], g.wall / 1e6);
                        if (g.wall < bestWall) {
                            bestWall = g.wall;
                            best = new Choice(PRICES[i], late, gain, lateGain);
                        }
                        if (PRICES[i] == now.price && late == now.latePrice && gain == now.gain && lateGain == now.lateGain) nowWall = g.wall;
                    }
                }
            }
        }
        if (bestWall < nowWall * BETTER) choice = best;
        lastPlay = play;
        plays++;
        return choice.price;
    }

    /** Simulates wave cutting and estimates total wall time for the given parameters. */
    public static Guess predict(double[] xs, double[] zs, double[] ws, int n, int max, double band, int min, int minLate, int waves, double defer, double gain, double waveCost) {
        return predict(xs, zs, ws, n, max, band, min, minLate, waves, defer, defer, gain, gain, waveCost);
    }

    public static Guess predict(double[] xs, double[] zs, double[] ws, int n, int max, double band, int min, int minLate, int waves, double defer, double lateDefer,
        double gain, double lateGain, double waveCost) {
        Guess g = new Guess();
        int[] ids = new int[n];
        for (int i = 0; i < n; i++) {
            ids[i] = i;
            g.total += ws[i];
        }
        int left = n;
        double[] wx = xs, wz = zs, ww = ws;
        CellMap.Refused[] why = new CellMap.Refused[1];
        for (int w = 0; w < waves && left > 0; w++) {
            CellMap map = CellMap.build(wx, wz, ww, left, max, band, w == 0 ? min : minLate, w == 0 ? defer : lateDefer, w == 0 ? gain : lateGain, why);
            if (map == null) break;
            double[] per = new double[map.count];
            int next = 0;
            double[] nx = new double[left], nz = new double[left], nw = new double[left];
            for (int i = 0; i < left; i++) {
                if (map.reach(wx[i], wz[i]) >= band) {
                    per[map.ownerAt(wx[i], wz[i])] += ww[i];
                } else {
                    nx[next] = wx[i];
                    nz[next] = wz[i];
                    nw[next++] = ww[i];
                }
            }
            double most = 0;
            for (double p : per) most = Math.max(most, p);
            g.waves += most + waveCost;
            g.waveCount++;
            left = next;
            wx = nx;
            wz = nz;
            ww = nw;
        }
        for (int i = 0; i < left; i++) g.rest += ww[i];
        g.wall = g.waves + g.rest;
        return g;
    }

    public static String text() {
        if (!ON) return " plan[ off price=" + CellMap.DEFER + " ]";
        Choice c = choice;
        StringBuilder out = new StringBuilder(String.format(Locale.ROOT, " plan[ price=%.2f late=%.2f gain=%.2f lateGain=%.2f plays=%d", c.price, c.latePrice, c.gain, c.lateGain, plays));
        double[] play = lastPlay;
        for (int i = 0; i < play.length; i++) out.append(String.format(Locale.ROOT, " p%.2f=%.1f", PRICES[i], play[i]));
        return out.append(" ]").toString();
    }
}
