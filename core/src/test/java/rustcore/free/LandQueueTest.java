package rustcore.free;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Property test for LandQueue: applies random section loads/unloads across partial-stop windows,
 * verifying stopped regions stay untouched and final land matches serial application. */
final class LandQueueTest {
    private LandQueueTest() {}

    static void run(long seed, int ops) {
        Random random = new Random(seed);
        Sim serial = new Sim(seed, 1_000_000), staged = new Sim(seed, 1_000_000);
        LandQueue queue = new LandQueue();
        Set<Long> loaded = new HashSet<>();
        int windows = 0, deferred = 0, maxQueued = 0, blockedWindows = 0, maxRegions = 0;
        int done = 0;
        while (done < ops) {
            int n = 1 + random.nextInt(8);
            for (int i = 0; i < n && done < ops; i++, done++) {
                int cl = random.nextInt(6);
                long s = random.nextInt(10) == 0 ? Land.key(random.nextInt(240), random.nextInt(8)) : Land.key(cl * 40 + random.nextInt(7), random.nextInt(7));
                int kind = loaded.contains(s) ? LandQueue.REMOVE : LandQueue.ADD;
                if (kind == LandQueue.ADD) {
                    loaded.add(s);
                    serial.land.add(s);
                } else {
                    loaded.remove(s);
                    serial.land.remove(s);
                }
                queue.add(kind, s);
            }
            windows++;
            Set<Region> stopped = new HashSet<>();
            if (random.nextInt(5) != 0) for (Region r : staged.land.regions()) if (random.nextInt(3) == 0) stopped.add(r);
            Map<Region, Set<Long>> before = new HashMap<>();
            for (Region r : stopped) before.put(r, new HashSet<>(r.sections()));
            int queued = queue.size();
            int applied = queue.drain(staged.land, r -> !stopped.contains(r), (kind, s) -> {
                if (kind == LandQueue.ADD) staged.land.add(s);
                else staged.land.remove(s);
            });
            for (Region r : stopped) {
                check(!r.retired(), "land queue: a stopped region was merged away or retired in window " + windows);
                check(r.sections().equals(before.get(r)), "land queue: a stopped region's land changed in window " + windows);
            }
            if (!queue.isEmpty()) {
                blockedWindows++;
                long[] head = queue.peek();
                boolean blocked = false;
                for (Region r : LandQueue.involved(staged.land, (int) head[0], head[1])) blocked |= stopped.contains(r);
                check(blocked, "land queue: the drain stopped before a change that involves no stopped region");
                check(!queue.blockers(staged.land, r -> !stopped.contains(r)).isEmpty(), "land queue: queued changes without a blocker");
            }
            deferred += queued - applied;
            maxRegions = Math.max(maxRegions, staged.land.regions().size());
            maxQueued = Math.max(maxQueued, queue.size());
        }
        queue.drain(staged.land, r -> true, (kind, s) -> {
            if (kind == LandQueue.ADD) staged.land.add(s);
            else staged.land.remove(s);
        });
        check(queue.isEmpty(), "land queue: changes left with every region parked");
        check(sameLand(serial.land, staged.land), "land queue: the land differs from the serial order");
        String a = staged.land.audit();
        check(a == null || a.isEmpty(), "land queue: audit: " + a);
        System.out.printf("land queue seed %d: %d changes, %d windows (%d left changes queued), %d change-windows deferred, at most %d queued, up to %d regions, %d at the end: same land as serial%n",
            seed, ops, windows, blockedWindows, deferred, maxQueued, maxRegions, staged.land.regions().size());
    }

    /** True if both lands have the same section partition (ignoring region IDs). */
    private static boolean sameLand(Land x, Land y) {
        List<Set<Long>> gx = new ArrayList<>(), gy = new ArrayList<>();
        for (Region r : x.regions()) gx.add(new HashSet<>(r.sections()));
        for (Region r : y.regions()) gy.add(new HashSet<>(r.sections()));
        return new HashSet<>(gx).equals(new HashSet<>(gy));
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
