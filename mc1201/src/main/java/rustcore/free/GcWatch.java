package rustcore.free;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * -Druby.report=on only: tracks JVM garbage collection pauses so the report can tell a slow
 * item from a stop-the-world pause that landed on it. Two sources, both read off the hot path:
 * <ul>
 * <li>the GarbageCollectorMXBeans' count and time, as deltas over each report period (read only when the report is written);
 * <li>the beans' end-of-collection notifications (com.sun.management), each with its start and end, kept in a ring, so that an item over
 * 5 ms (RegionReport.slow) can be checked against them when the report is written. The notifications come on a JMX thread some time
 * after the pause; checking at report time (30 s later) sees all but those of the last moments.
 * </ul>
 * Beans that count concurrent cycles rather than pauses (ZGC's and Shenandoah's "... Cycles"; their pauses have "... Pauses" beans) are
 * reported apart and are not used for the overlap: a concurrent cycle runs beside the application. "G1 Concurrent GC" (JDK 20 and later,
 * JDK-8297247) is a pause bean despite its name: it counts G1's stop-the-world Remark and Cleanup pauses, which with class unloading on a
 * big modded heap can take tens of ms, so it is counted with the pauses and listened to like them. Nothing is installed without the
 * report.
 */
final class GcWatch {
    private static final int RING = 4096;
    /** Slack for the overlap test: the notification times are whole milliseconds. */
    private static final long SLACK = 1_000_000L;
    private static final long[] START = new long[RING], END = new long[RING];
    private static long written;
    private static long maxPause;
    private static String maxWho = "";
    private static List<GarbageCollectorMXBean> beans = List.of();
    private static long[] lastCount, lastTime;
    private static boolean started, listening;

    private GcWatch() {}

    /** Concurrent cycle beans versus pause beans, by name (HotSpot's names; "G1 Concurrent GC" counts pauses, see the class text). */
    static boolean concurrent(String name) {
        return name.contains("Cycles");
    }

    /** Server thread, at the first report window: the baseline of the deltas and the notification listener. */
    static synchronized void start() {
        if (started) return;
        started = true;
        beans = new ArrayList<>(ManagementFactory.getGarbageCollectorMXBeans());
        lastCount = new long[beans.size()];
        lastTime = new long[beans.size()];
        for (int i = 0; i < beans.size(); i++) {
            lastCount[i] = beans.get(i).getCollectionCount();
            lastTime[i] = beans.get(i).getCollectionTime();
        }
        try {
            listening = Listen.install(beans);
        } catch (Throwable t) {
            // No com.sun.management (another JVM): only the deltas, no overlap marks.
            listening = false;
        }
    }

    /** JMX notification thread: one pause, start and end in System.nanoTime terms. */
    static synchronized void pause(String who, long startNs, long endNs) {
        int i = (int) (written++ % RING);
        START[i] = startNs;
        END[i] = endNs;
        if (endNs - startNs > maxPause) {
            maxPause = endNs - startNs;
            maxWho = who;
        }
    }

    /** Did a recorded GC pause overlap the span [start, end] (nanoTime)? False when unknown (no listener, no span). */
    static synchronized boolean overlaps(long start, long end) {
        if (!listening || end == 0) return false;
        long n = Math.min(written, RING);
        for (long k = 0; k < n; k++) {
            int i = (int) ((written - 1 - k) % RING);
            if (START[i] - SLACK < end && END[i] + SLACK > start) return true;
            // The ring is in end order (pauses do not overlap each other): older pauses end before this one started.
            if (END[i] + SLACK < start) break;
        }
        return false;
    }

    /** Server thread, at report time: the GC line of the period; resets the deltas and the longest pause. */
    static synchronized String report(double secs) {
        if (!started) start();
        StringBuilder pauses = new StringBuilder(), cycles = new StringBuilder();
        long count = 0, time = 0;
        for (int i = 0; i < beans.size(); i++) {
            GarbageCollectorMXBean b = beans.get(i);
            long c = b.getCollectionCount(), t = b.getCollectionTime();
            long dc = c < 0 ? 0 : c - lastCount[i], dt = t < 0 ? 0 : t - lastTime[i];
            lastCount[i] = c;
            lastTime[i] = t;
            boolean conc = concurrent(b.getName());
            StringBuilder to = conc ? cycles : pauses;
            if (to.length() > 0) to.append(", ");
            to.append(String.format(Locale.ROOT, "%s %d / %d ms", b.getName(), dc, dt));
            if (!conc) {
                count += dc;
                time += dt;
            }
        }
        String line = String.format(Locale.ROOT, "[ruby report] GC over %.0f s: %d pauses, %d ms in all (%.1f ms/s), longest %s [%s]%s", secs, count, time,
            secs > 0 ? time / secs : 0, listening ? String.format(Locale.ROOT, "%.1f ms (%s)", maxPause / 1e6, maxWho) : "unknown (no GC notifications)",
            pauses, cycles.length() > 0 ? "; concurrent cycles (not pauses): " + cycles : "");
        maxPause = 0;
        maxWho = "";
        return line;
    }

    /** The notification part, in a class of its own: com.sun.management is loaded only here, so a JVM without it only loses the marks. */
    private static final class Listen {
        static boolean install(List<GarbageCollectorMXBean> beans) {
            java.lang.management.RuntimeMXBean rt = ManagementFactory.getRuntimeMXBean();
            boolean any = false;
            for (GarbageCollectorMXBean b : beans) {
                if (concurrent(b.getName()) || !(b instanceof javax.management.NotificationEmitter e)) continue;
                e.addNotificationListener((n, hb) -> {
                    if (!com.sun.management.GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(n.getType())) return;
                    var info = com.sun.management.GarbageCollectionNotificationInfo.from((javax.management.openmbean.CompositeData) n.getUserData());
                    var gi = info.getGcInfo();
                    // GcInfo's times and the JVM uptime are milliseconds on the same clock (since JVM start); map them onto nanoTime now.
                    long nowNs = System.nanoTime(), upMs = rt.getUptime();
                    long endNs = nowNs - (upMs - gi.getEndTime()) * 1_000_000L;
                    long startNs = endNs - Math.max(0, gi.getEndTime() - gi.getStartTime()) * 1_000_000L;
                    pause(info.getGcName() + " " + info.getGcCause(), startNs, endNs);
                }, null, null);
                any = true;
            }
            return any;
        }
    }
}
