package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * R17: the free-mode entity id lookup walks in insertion order, as the vanilla Int2ObjectLinkedOpenHashMap does, not in hash order.
 * Single-thread random changes are checked against a LinkedHashMap; walks during changes from other threads never fail.
 */
final class OrderTest {
    private OrderTest() {}

    static void run() throws InterruptedException {
        // The scenario of the bug: id 100 loaded first, 128 later; in a 64-slot hash table 128 came first.
        OrderedIdMap<String> m = new OrderedIdMap<>();
        m.put(100, "a");
        m.put(5, "b");
        m.put(128, "c");
        m.put(64, "d");
        check(keys(m).equals(List.of(100, 5, 128, 64)), "order: insertion order " + keys(m));
        m.put(5, "b2");
        check(keys(m).equals(List.of(100, 5, 128, 64)) && "b2".equals(m.get(5)), "order: put on an existing id keeps its place");
        m.remove(100);
        m.put(100, "a2");
        check(keys(m).equals(List.of(5, 128, 64, 100)), "order: removed and added again goes to the end " + keys(m));

        Random random = new Random(17);
        OrderedIdMap<Integer> map = new OrderedIdMap<>();
        LinkedHashMap<Integer, Integer> ref = new LinkedHashMap<>();
        boolean same = true;
        for (int i = 0; i < 200_000 && same; i++) {
            int key = random.nextInt(5000);
            if (random.nextInt(3) == 0) {
                same = java.util.Objects.equals(map.remove(key), ref.remove(key));
            } else {
                same = java.util.Objects.equals(map.put(key, i), ref.put(key, i));
            }
            if (i % 997 == 0) same &= walk(map).equals(new ArrayList<>(ref.entrySet())) && map.size() == ref.size();
        }
        same &= walk(map).equals(new ArrayList<>(ref.entrySet()));
        check(same, "order: same order and content as LinkedHashMap");

        OrderedIdMap<Integer> shared = new OrderedIdMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicBoolean failed = new AtomicBoolean();
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            int seed = t;
            threads.add(new Thread(() -> {
                Random r = new Random(seed);
                while (!stop.get()) {
                    int key = r.nextInt(2000);
                    if (r.nextBoolean()) shared.put(key, key); else shared.remove(key);
                }
            }));
        }
        threads.add(new Thread(() -> {
            try {
                while (!stop.get()) {
                    java.util.Set<Integer> seen = new java.util.HashSet<>();
                    for (Map.Entry<Integer, Integer> e : shared.entries()) {
                        if (!seen.add(e.getKey()) || !e.getKey().equals(e.getValue())) failed.set(true);
                    }
                }
            } catch (RuntimeException e) {
                failed.set(true);
            }
        }));
        for (Thread t : threads) t.start();
        Thread.sleep(1000);
        stop.set(true);
        for (Thread t : threads) t.join();
        List<Map.Entry<Integer, Integer>> end = shared.entries();
        boolean agree = end.size() == shared.size();
        for (Map.Entry<Integer, Integer> e : end) agree &= e.getValue().equals(shared.get(e.getKey()));
        check(!failed.get(), "order: walks during changes never fail or repeat an id");
        check(agree, "order: id lookup and walk order agree after concurrent changes");
        System.out.println("order done");
    }

    private static List<Integer> keys(OrderedIdMap<?> m) {
        List<Integer> out = new ArrayList<>();
        for (Map.Entry<Integer, ?> e : m.entries()) out.add(e.getKey());
        return out;
    }

    private static List<Map.Entry<Integer, Integer>> walk(OrderedIdMap<Integer> m) {
        List<Map.Entry<Integer, Integer>> out = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : m.entries()) out.add(Map.entry(e.getKey(), e.getValue()));
        return out;
    }
}
