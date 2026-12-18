package rustcore.free;

import java.util.Locale;

/** Measures server-window stages and park waits only with reporting enabled. Marks run on the server thread; Fabric level events may be
 * counted inside the level tick, unlike Forge's outer events. */
final class WindowTimes {
    static final boolean ON = RegionReport.ON;

    static final int ISOLATE = 0, SPAWN_TOTAL = 1, MAIL = 2, LAND = 3, QUEUE = 4, SERVER_PRE = 5, FUNCTIONS = 6, LEVEL_EVENTS = 7,
        LEVEL_TICK = 8, CONNECTIONS = 9, PLAYERS = 10, CHILDREN_REST = 11, SERVER_POST = 12, ENTITY_MANAGER = 13, END_PREP = 14,
        BUCKET = 15, COUNT_ENTITIES = 16, ELIGIBLE = 17, TRACKER = 18, PUBLISH = 19, REPORT = 20, PARTS = 21;
    private static final String[] NAMES = {"isolate", "spawnStateTotal", "mail drainAll", "land ops+pins", "queue", "tickServer pre (ServerTickEvent pre)",
        "functions", "level events+timeSync", "level globals (ServerLevel.tick)", "connections (packets, player doTick)", "playerList.tick",
        "tickChildren tail", "tickServer post (status, autosave, ServerTickEvent post)", "entityManager.tick", "windowEnd other (drain, clock, range)",
        "bucket", "countEntities", "eligible+spawnChunks", "tracker (VOID, Carpet)", "collect+publish", "report (this report, every 30 s)"};

    // Server thread only.
    private static final long[] cur = new long[PARTS], sum = new long[PARTS], max = new long[PARTS];
    private static long last;
    private static boolean open;
    private static long windows, windowSum, windowMax;
    private static long parks, parkSum, parkMax, slowSum, slowMax, shadowSum, shadowMax, shadowWindows;
    private static String slowWho = "-";
    private static final java.util.HashMap<String, Integer> lastToPark = new java.util.HashMap<>();

    private WindowTimes() {}

    static void begin(long now) {
        java.util.Arrays.fill(cur, 0);
        last = now;
        open = true;
    }

    static void mark(int part) {
        if (!open) return;
        long now = System.nanoTime();
        cur[part] += now - last;
        last = now;
    }

    /** Marks a window part only when called on the Server thread while a window is open. */
    static void markIfWindow(int part) {
        if (!open) return;
        Global g = Global.current();
        if (g == null || Thread.currentThread() != g.thread || !g.globalOpen) return;
        mark(part);
    }

    static void end(long now) {
        if (!open) return;
        open = false;
        long total = 0;
        for (int i = 0; i < PARTS; i++) {
            sum[i] += cur[i];
            max[i] = Math.max(max[i], cur[i]);
            total += cur[i];
        }
        windows++;
        windowSum += total;
        windowMax = Math.max(windowMax, total);
    }

    /** Records window park duration, slowest parking region, and shadow mid-tick count on the Server thread. */
    static void park(long ask, long taken, long lastParkAt, java.util.List<RegionData> live) {
        parks++;
        long wait = taken - ask;
        parkSum += wait;
        parkMax = Math.max(parkMax, wait);
        RegionData slowest = null;
        long slowAt = 0;
        int shadow = 0;
        for (RegionData d : live) {
            if (d.repShadowAsk == ask) shadow++;
            if (d.repParkAsk != ask) continue;
            long at = d.repParkedAt;
            if (slowest == null || at - slowAt > 0) {
                slowest = d;
                slowAt = at;
            }
        }
        shadowSum += shadow;
        shadowMax = Math.max(shadowMax, shadow);
        if (shadow > 0) shadowWindows++;
        String who = slowest == null ? null : slowest.fl.level.dimension().location() + " region " + slowest.region.id;
        if (lastParkAt - ask > 0 && (slowest == null || lastParkAt - slowAt > 1_000_000L)) {
            slowAt = lastParkAt;
            who = "(a region asked at its tick end)";
        }
        if (who != null) {
            long slow = slowAt - ask;
            slowSum += slow;
            if (slow > slowMax) {
                slowMax = slow;
                slowWho = who;
            }
            lastToPark.merge(who, 1, Integer::sum);
        }
    }

    static String report() {
        long n = Math.max(1, windows), p = Math.max(1, parks);
        StringBuilder b = new StringBuilder(String.format(Locale.ROOT,
            "[report] window %d windows: mean %.2f ms, max %.1f ms; park %.2f ms mean, max %.1f ms; slowest region parked %.2f ms after the ask (mean), "
                + "max %.1f ms (%s); shadow (window grace %d ms): regions still mid-tick %.2f per window, max %d, in %d of %d windows; last to park:",
            windows, windowSum / 1e6 / n, windowMax / 1e6, parkSum / 1e6 / p, parkMax / 1e6, slowSum / 1e6 / p, slowMax / 1e6, slowWho,
            Scheduler.SHADOW_GRACE / 1_000_000L, shadowSum / (double) p, shadowMax, shadowWindows, parks));
        lastToPark.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(5)
            .forEach(e -> b.append(' ').append(e.getKey()).append(" x").append(e.getValue()));
        b.append("\n[report] window parts, mean / max ms per window:");
        for (int i = 0; i < PARTS; i++) {
            if (max[i] == 0) continue;
            b.append(String.format(Locale.ROOT, " %s %.3f/%.1f;", NAMES[i], sum[i] / 1e6 / n, max[i] / 1e6));
        }
        java.util.Arrays.fill(sum, 0);
        java.util.Arrays.fill(max, 0);
        windows = windowSum = windowMax = 0;
        parks = parkSum = parkMax = slowSum = slowMax = shadowSum = shadowMax = shadowWindows = 0;
        slowWho = "-";
        lastToPark.clear();
        return b.toString();
    }
}
