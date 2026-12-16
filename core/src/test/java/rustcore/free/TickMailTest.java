package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TickMail (fix): the per-region mailbox of tick writes from threads that may not touch the region. A small model of a region's
 * LevelTicks stands in for the game's: containers per chunk, a container dedups a tick by position, a tick for a chunk without a
 * container is dropped (vanilla: "Trying to schedule tick in not loaded position"), removing a container leaves its ticks in the
 * container (the chunk saves them).
 */
final class TickMailTest {
    /** One posted write, as RegionTicks.Mail. */
    record Op(int kind, long chunk, int pos, long trigger, int priority) {
        static final int SCHEDULE = 0, ADD = 1, REMOVE = 2, CLEAR = 3;
    }

    /** The model region tick maps. A container: position to (trigger, priority), first one kept. */
    static final class Ticks {
        final Map<Long, Map<Integer, long[]>> containers = new HashMap<>();
        final List<Map<Integer, long[]>> removed = new ArrayList<>();
        int dropped;

        void apply(Op o) {
            switch (o.kind()) {
                case Op.ADD -> containers.put(o.chunk(), new TreeMap<>());
                case Op.REMOVE -> {
                    Map<Integer, long[]> c = containers.remove(o.chunk());
                    if (c != null) removed.add(c);
                }
                case Op.CLEAR -> containers.values().forEach(c -> c.keySet().removeIf(p -> p >= o.pos() && p < o.pos() + 16));
                default -> {
                    Map<Integer, long[]> c = containers.get(o.chunk());
                    if (c == null) dropped++;
                    else c.putIfAbsent(o.pos(), new long[] {o.trigger(), o.priority()});
                }
            }
        }
    }

    static void run() throws InterruptedException {
        order();
        addThenRemove();
        concurrent();
        retire();
    }

    /** Post order is apply order; writes posted while the holder drains are applied in the same drain; a container dedups. */
    static void order() {
        TickMail<Op> mail = new TickMail<>();
        Ticks t = new Ticks();
        boolean emptyFirst = mail.isEmpty();
        mail.post(new Op(Op.SCHEDULE, 1, 5, 10, 0)); // before the chunk is there: dropped, as vanilla
        mail.post(new Op(Op.ADD, 1, 0, 0, 0));
        mail.post(new Op(Op.SCHEDULE, 1, 5, 12, 1));
        mail.post(new Op(Op.SCHEDULE, 1, 5, 11, 2)); // same position: the container keeps the first
        mail.post(new Op(Op.SCHEDULE, 1, 6, 13, 0));
        boolean notEmpty = !mail.isEmpty() && mail.size() == 5;
        List<Op> seen = new ArrayList<>();
        int n = mail.drain(o -> {
            seen.add(o);
            t.apply(o);
            if (seen.size() == 2) mail.post(new Op(Op.SCHEDULE, 1, 7, 14, 0)); // posted while draining
        });
        Map<Integer, long[]> c = t.containers.get(1L);
        boolean inOrder = seen.size() == 6 && seen.get(0).kind() == Op.SCHEDULE && seen.get(1).kind() == Op.ADD && seen.get(5).pos() == 7;
        boolean result = n == 6 && t.dropped == 1 && c != null && c.size() == 3 && c.get(5)[0] == 12 && c.get(5)[1] == 1;
        System.out.printf("tick mail order: emptyFirst=%b notEmpty=%b drained=%d inOrder=%b result=%b emptyAfter=%b%n", emptyFirst, notEmpty, n, inOrder, result,
            mail.isEmpty());
        check(emptyFirst && notEmpty && inOrder && result && mail.isEmpty() && mail.size() == 0, "tick mail: applied in post order, dedup, drop as vanilla");
    }

    /**
     * A chunk loaded and unloaded before the owner drained: applied in order, so its ticks go into its container and leave with it (the
     * chunk saves them), and nothing stays registered. Unload then reload: the new container is registered, the old one is not.
     */
    static void addThenRemove() {
        TickMail<Op> mail = new TickMail<>();
        Ticks t = new Ticks();
        mail.post(new Op(Op.ADD, 2, 0, 0, 0));
        mail.post(new Op(Op.SCHEDULE, 2, 3, 20, 0));
        mail.post(new Op(Op.REMOVE, 2, 0, 0, 0));
        mail.post(new Op(Op.SCHEDULE, 2, 4, 21, 0)); // after the unload: dropped
        mail.drain(t::apply);
        boolean gone = !t.containers.containsKey(2L) && t.removed.size() == 1 && t.removed.get(0).containsKey(3) && t.dropped == 1;

        Ticks u = new Ticks();
        u.apply(new Op(Op.ADD, 3, 0, 0, 0));
        u.apply(new Op(Op.SCHEDULE, 3, 1, 30, 0));
        mail.post(new Op(Op.REMOVE, 3, 0, 0, 0));
        mail.post(new Op(Op.ADD, 3, 0, 0, 0));
        mail.post(new Op(Op.SCHEDULE, 3, 2, 31, 0));
        mail.post(new Op(Op.CLEAR, 0, 0, 0, 0)); // clears positions 0..15 of every container: the tick at 2 goes
        mail.post(new Op(Op.SCHEDULE, 3, 17, 32, 0));
        mail.drain(u::apply);
        Map<Integer, long[]> c = u.containers.get(3L);
        boolean reloaded = c != null && c.size() == 1 && c.containsKey(17) && u.removed.size() == 1 && u.removed.get(0).containsKey(1);
        System.out.printf("tick mail add/remove: gone=%b reloaded=%b%n", gone, reloaded);
        check(gone, "tick mail: add, schedule, remove in order leave no container and keep the tick with the chunk");
        check(reloaded, "tick mail: remove, add, schedule, clear in order");
    }

    /** Many posters, one holder draining all the time: every write applied once, each poster's writes in its order. */
    static void concurrent() throws InterruptedException {
        TickMail<Op> mail = new TickMail<>();
        int threads = 6, each = 50_000;
        CountDownLatch go = new CountDownLatch(1), done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            int id = i;
            Thread th = new Thread(() -> {
                try {
                    go.await();
                    for (int k = 0; k < each; k++) mail.post(new Op(Op.SCHEDULE, id, k, 0, 0));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "tickmail-post-" + i);
            th.setDaemon(true);
            th.start();
        }
        int[] last = new int[threads];
        java.util.Arrays.fill(last, -1);
        boolean[] ordered = {true};
        long[] total = {0};
        go.countDown();
        while (done.getCount() > 0 || !mail.isEmpty()) {
            total[0] += mail.drain(o -> {
                int id = (int) o.chunk();
                if (o.pos() != last[id] + 1) ordered[0] = false;
                last[id] = o.pos();
            });
            Thread.onSpinWait();
        }
        total[0] += mail.drain(o -> last[(int) o.chunk()] = o.pos());
        System.out.printf("tick mail concurrent: applied %d of %d, ordered=%b, size=%d%n", total[0], (long) threads * each, ordered[0], mail.size());
        check(total[0] == (long) threads * each && ordered[0] && mail.isEmpty() && mail.size() == 0, "tick mail: concurrent posts all applied once, in each poster's order");
    }

    /**
     * Retirement: posters keep posting while the Server thread closes the mailbox and drains it once more. A post that comes back false
     * goes to the new owner. Every write ends up applied exactly once, in the old or in the new region.
     */
    static void retire() throws InterruptedException {
        long movedAll = 0;
        for (int round = 0; round < 20; round++) {
            TickMail<Op> old = new TickMail<>(), next = new TickMail<>();
            int threads = 4, each = 20_000;
            AtomicInteger moved = new AtomicInteger();
            CountDownLatch go = new CountDownLatch(1), done = new CountDownLatch(threads);
            for (int i = 0; i < threads; i++) {
                int id = i;
                Thread th = new Thread(() -> {
                    try {
                        go.await();
                        for (int k = 0; k < each; k++) {
                            Op o = new Op(Op.SCHEDULE, id, k, 0, 0);
                            if (!old.post(o)) {
                                moved.incrementAndGet();
                                next.post(o);
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                }, "tickmail-retire-" + i);
                th.setDaemon(true);
                th.start();
            }
            boolean[][] seen = new boolean[threads][each];
            int[] twice = {0};
            go.countDown();
            // Close while the posters still post (after an eighth of the writes), so the take-back path runs.
            int got = 0;
            while (got < threads * each / 8 && done.getCount() > 0) got += old.drain(o -> mark(seen, twice, o));
            old.close();
            old.drain(o -> mark(seen, twice, o));
            done.await();
            int late = old.size();
            next.drain(o -> mark(seen, twice, o));
            int missing = 0;
            for (boolean[] s : seen) for (boolean b : s) if (!b) missing++;
            if (round == 0 || missing > 0 || twice[0] > 0 || late > 0) {
                System.out.printf("tick mail retire round %d: moved %d, missing %d, twice %d, left in the closed mailbox %d%n", round, moved.get(), missing, twice[0], late);
            }
            movedAll += moved.get();
            check(missing == 0 && twice[0] == 0 && late == 0 && old.closed(), "tick mail retire: no write lost or applied twice (round " + round + ")");
        }
        System.out.printf("tick mail retire: %d writes taken back and moved in 20 rounds%n", movedAll);
        check(movedAll > 0, "tick mail retire: the close came while posters still posted (take-back path exercised)");
    }

    private static void mark(boolean[][] seen, int[] twice, Op o) {
        boolean[] s = seen[(int) o.chunk()];
        if (s[o.pos()]) twice[0]++;
        s[o.pos()] = true;
    }
}
