package rustcore.free;

import java.util.Locale;

/**
 * Report timing (-Druby.report=on only; without it every call is a constant false test the JIT drops): where the
 * Server thread's window time goes. The window is cut by marks: each {@link #mark} adds the time since the previous mark to one part.
 * Marks come from Global.tickFree, FreeLevel.windowBegin/windowEnd and the tick hooks of rustcore.mixin.free.ServerLoopMixin and
 * ServerLevelMixin, all on the Server thread while the window is open. Per window the parts are summed; the 30 s report prints each part's
 * mean per window and its largest single window, plus the park (the wait for the regions) with the region that parked last.
 *
 * <p>Mod tick events: Forge fires ServerTickEvent.START at the head of tickServer (part SERVER_PRE) and END at its end (SERVER_POST),
 * LevelTickEvent START/END around ServerLevel.tick (LEVEL_EVENTS, with the time sync packets). Fabric's START/END_SERVER_TICK are in the
 * same two parts; its world tick events are injected into ServerLevel.tick itself, so on Fabric they may land in LEVEL_TICK (the level's
 * own globals: border, weather, time, sleep, raids, custom spawners). Per-mod times would need a hook per listener; not measured.
 */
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
    // The park: wait for the regions, the slowest region's park after the ask (and which one), the shadow audit.
    private static long parks, parkSum, parkMax, slowSum, slowMax, shadowSum, shadowMax, shadowWindows;
    private static String slowWho = "-";
    private static final java.util.HashMap<String, Integer> lastToPark = new java.util.HashMap<>();

    private WindowTimes() {}

    /** Server thread: the window opens now (all regions held). */
    static void begin(long now) {
        java.util.Arrays.fill(cur, 0);
        last = now;
        open = true;
    }

    /** Server thread inside the window: the time since the last mark goes to this part. Outside the window (or on another thread) nothing. */
    static void mark(int part) {
        if (!open) return;
        long now = System.nanoTime();
        cur[part] += now - last;
        last = now;
    }

    /** From a hook that may run anywhere: only the Server thread inside the window marks. */
    static void markIfWindow(int part) {
        if (!open) return;
        Global g = Global.current();
        if (g == null || Thread.currentThread() != g.thread || !g.globalOpen) return;
        mark(part);
    }

    /** Server thread: the window ends; its parts go into the sums. */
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

    /**
     * Server thread, after the take: the park of this window. {@code ask} is when the park began. Each region whose tick ended parked for
     * it wrote its end inside that tick (RegionReport.park, before Gate.endTick, so it is visible here after the take); ticks already running
     * at the ask and still at the grace are counted as the window STOP shadow. {@code lastParkAt} is Gate's time of the last parking endTick: a
     * region asked to park between its RegionReport.park and its endTick wrote nothing, so a later lastParkAt still counts as the slowest
     * park (named "asked at its tick end").
     */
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
        // A park endTick later than every recorded one (the mark sits just before endTick, so allow 1 ms) came from an unrecorded region.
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

    /** Server thread, from RegionReport.window: the report lines, then the sums start again. */
    static String report() {
        long n = Math.max(1, windows), p = Math.max(1, parks);
        StringBuilder b = new StringBuilder(String.format(Locale.ROOT,
            "[report] window %d windows: mean %.2f ms, max %.1f ms; park %.2f ms mean, max %.1f ms; slowest region parked %.2f ms after the ask (mean), "
                + "max %.1f ms (%s); shadow (Stage 2 grace %d ms): regions still mid-tick %.2f per window, max %d, in %d of %d windows; last to park:",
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
