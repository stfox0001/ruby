package rustcore.free;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Correlates slow items with GC stop-the-world pauses using bean deltas and JMX notifications.
 * Keeps concurrent cycles separate; G1 Concurrent GC counts Remark/Cleanup pauses on affected JDKs. */
final class GcWatch {
    private static final int RING = 4096;
    private static final long SLACK = 1_000_000L;
    private static final long[] START = new long[RING], END = new long[RING];
    private static long written;
    private static long maxPause;
    private static String maxWho = "";
    private static List<GarbageCollectorMXBean> beans = List.of();
    private static long[] lastCount, lastTime;
    private static boolean started, listening;

    private GcWatch() {}

    static boolean concurrent(String name) {
        return name.contains("Cycles");
    }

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
            listening = false;
        }
    }

    static synchronized void pause(String who, long startNs, long endNs) {
        int i = (int) (written++ % RING);
        START[i] = startNs;
        END[i] = endNs;
        if (endNs - startNs > maxPause) {
            maxPause = endNs - startNs;
            maxWho = who;
        }
    }

    /** Returns true if a recorded GC pause overlapped [start, end] in nanoTime terms. */
    static synchronized boolean overlaps(long start, long end) {
        if (!listening || end == 0) return false;
        long n = Math.min(written, RING);
        for (long k = 0; k < n; k++) {
            int i = (int) ((written - 1 - k) % RING);
            if (START[i] - SLACK < end && END[i] + SLACK > start) return true;
            if (END[i] + SLACK < start) break;
        }
        return false;
    }

    /** Server thread: formats and resets GC pause/cycle deltas and longest pause for the period. */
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

    /** Isolates com.sun.management references so JVMs without it only lose pause overlap marks. */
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
