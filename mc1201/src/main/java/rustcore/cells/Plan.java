package rustcore.cells;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Chooses the price of the work a cut pushes into a band ({@link CellMap#DEFER}) by playing whole ticks through: every wave is cut as
 * Phase cuts it, the band entities go on to the next wave, and what is left after the last wave counts in full, as on the region's own
 * thread. The predicted time of a tick is the sum over the waves of the heaviest cell plus a fixed cost per wave, plus the rest.
 *
 * <p>Why. A cut through a dense horde puts much work into its band. A low price takes such cuts, and when the later waves cannot cut that
 * band again (all of it stands around one spot), it is ticked on one thread at the end, while the other threads have nothing to do. A high
 * price keeps the dense spot inside one cell, which runs at the same time as the other cells. Which one is faster depends on how the horde
 * stands, so it is measured on the real positions and work, not fixed.
 *
 * <p>The first wave and the later waves get prices and least gains of their own. The later waves tick what stood
 * in the bands before; their own bands go on to yet another wave, so a cut there is often worth more than in the first wave. Played
 * through on 10 dumps of a dense horde of 2000 (cells-dump-*.txt, 2026-12-09), choosing all four together predicted entity phases 0 to 19
 * percent shorter (about 8 on average) than the best single price, mostly because the band strip after the first wave is cut again instead
 * of being ticked on one thread at the end. One play of all 80 combinations takes 50 to 90 ms on the plan thread.
 *
 * <p>Only arrays of numbers are read, never game objects, so the play runs on a thread of its own and costs the server thread nothing but
 * one copy of three arrays every {@link #EVERY} ticks. The result is used from the next tick on.
 */
public final class Plan {
    /** Prices that are tried. 0.5 was the fixed price before. */
    static final double[] PRICES = {0.25, 0.5, 1, 2, 4};
    /** Prices tried for the later waves. */
    static final double[] LATE_PRICES = {0.1, 0.25, 0.5, 1};
    /** Least gains tried for the first wave and for the later waves. */
    static final double[] GAINS = {CellMap.GAIN, 0.05}, LATE_GAINS = {CellMap.GAIN, 0};
    /** Ticks between two plays. */
    static final int EVERY = Integer.getInteger(rustcore.RubyProperties.key("ruby.cells.planEvery"), 20);
    /** Cost of one wave besides its heaviest cell, in nanoseconds: cutting, giving out, waking the workers, the barrier. */
    static final double WAVE_COST = 600_000;
    /** A new price must be this much faster by the play than the one in use, so the choice does not flicker. */
    private static final double BETTER = 0.95;
    /** Off with -Druby.cells.plan=off: the fixed price of CellMap.DEFER. */
    static final boolean ON = !"off".equals(System.getProperty(rustcore.RubyProperties.key("ruby.cells.plan"), "on"));

    private static final ExecutorService THREAD = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ruby cell plan");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    /** The choice in use: prices and least gains of wave 0 and of the later waves. Replaced as a whole, so a tick reads one choice. */
    private static volatile Choice choice = new Choice(CellMap.DEFER, CellMap.DEFER, CellMap.GAIN, CellMap.GAIN);
    /** Predicted tick of each price in the last play, in milliseconds; for the report. */
    private static volatile double[] lastPlay = new double[0];
    private static volatile long plays;

    private Plan() {}

    /** Prediction of one tick for one price. */
    public static final class Guess {
        /** Predicted nanoseconds (or units of the work) of the whole entity phase without the players. */
        public double wall;
        /** Sum of the heaviest cells of all waves. */
        public double waves;
        /** Work left for the end. */
        public double rest;
        public int waveCount;
        /** Total work. */
        public double total;
    }

    /** Settings of the cutter for one tick. */
    public record Choice(double price, double latePrice, double gain, double lateGain) {
        public double price(int wave) {
            return wave == 0 ? price : latePrice;
        }

        public double gain(int wave) {
            return wave == 0 ? gain : lateGain;
        }
    }

    private static final Choice FIXED = new Choice(CellMap.DEFER, CellMap.DEFER, CellMap.GAIN, CellMap.GAIN);

    /** The settings for the cuts of this tick. Read once per tick. */
    public static Choice choice() {
        return ON ? choice : FIXED;
    }

    /** The price for the first wave of this tick. */
    public static double price() {
        return choice().price;
    }

    /** Server thread, before wave 0: every EVERY ticks hands a copy of the positions and work to the plan thread. */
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

    /**
     * Plays all combinations through and takes the fastest. Returns the price of wave 0. For the report, play[i] is the best tick with
     * PRICES[i] for wave 0, over all later prices and gains.
     */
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

    /**
     * Plays one tick through as Phase does it: up to {@code waves} waves, the first with {@code min} entities per cell, the later ones with
     * {@code minLate}; an entity closer than {@code band} to a cut waits for the next wave; what is left counts in full.
     */
    public static Guess predict(double[] xs, double[] zs, double[] ws, int n, int max, double band, int min, int minLate, int waves, double defer, double gain, double waveCost) {
        return predict(xs, zs, ws, n, max, band, min, minLate, waves, defer, defer, gain, gain, waveCost);
    }

    /** The same with a price and a least gain for wave 0 and others for the later waves. */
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

    /** For the report: the price in use and the predicted tick of each price in milliseconds. */
    public static String text() {
        if (!ON) return " plan[ off price=" + CellMap.DEFER + " ]";
        Choice c = choice;
        StringBuilder out = new StringBuilder(String.format(Locale.ROOT, " plan[ price=%.2f late=%.2f gain=%.2f lateGain=%.2f plays=%d", c.price, c.latePrice, c.gain, c.lateGain, plays));
        double[] play = lastPlay;
        for (int i = 0; i < play.length; i++) out.append(String.format(Locale.ROOT, " p%.2f=%.1f", PRICES[i], play[i]));
        return out.append(" ]").toString();
    }
}
