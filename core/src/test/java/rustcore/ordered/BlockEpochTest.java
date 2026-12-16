package rustcore.ordered;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pins and deferred frees (plan section 6). Plain program: java -cp core/classes/java/main;core/classes/java/test
 * rustcore.ordered.BlockEpochTest [seconds]. Exit code 0 only if every check passed.
 */
public final class BlockEpochTest {
    static final List<String> FAILED = java.util.Collections.synchronizedList(new ArrayList<>());

    static void check(boolean ok, String what) {
        if (!ok) {
            FAILED.add(what);
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] args) throws Exception {
        double seconds = args.length > 0 ? Double.parseDouble(args[0]) : 3;
        run(seconds);
        System.out.println(FAILED.isEmpty() ? "BlockEpochTest ALL PASSED" : "BlockEpochTest FAILED " + FAILED);
        System.exit(FAILED.isEmpty() ? 0 : 1);
    }

    public static void run(double seconds) throws Exception {
        basics();
        concurrent(seconds, 4);
    }

    static void basics() {
        long e = BlockEpoch.now();
        BlockEpoch.bump();
        check(BlockEpoch.now() == e + 1, "bump raises by one");
        check(BlockEpoch.oldestPin() == Long.MAX_VALUE, "no pin at start");
        int a = BlockEpoch.pin();
        check(a >= 0 && BlockEpoch.pinnedAt(a) == BlockEpoch.now(), "a pin records the epoch");
        Set<Long> freed = ConcurrentHashMap.newKeySet();
        BlockEpoch.defer(11);
        check(BlockEpoch.release(freed::add) == 0 && freed.isEmpty(), "an older pin keeps a deferred free");
        int b = BlockEpoch.pin();
        check(b >= 0 && b != a, "a second pin has its own slot");
        BlockEpoch.unpin(a);
        check(BlockEpoch.release(freed::add) == 1 && freed.contains(11L), "a pin taken after the defer does not keep it");
        BlockEpoch.defer(12);
        BlockEpoch.unpin(b);
        check(BlockEpoch.release(freed::add) == 1 && freed.contains(12L) && BlockEpoch.waiting() == 0, "without pins everything is freed");
        int[] all = new int[BlockEpoch.PINS];
        boolean allTaken = true;
        for (int i = 0; i < all.length; i++) allTaken &= (all[i] = BlockEpoch.pin()) >= 0;
        check(allTaken && BlockEpoch.pin() == -1, "pins run out at PINS and then refuse");
        for (int slot : all) BlockEpoch.unpin(slot);
        check(BlockEpoch.oldestPin() == Long.MAX_VALUE, "all pins given back");
    }

    /**
     * Readers pin, then take addresses that are alive, check them while pinned and unpin. A freer makes addresses unreachable,
     * defers them and releases. No address a reader took after its pin may be freed while that pin is held.
     */
    static void concurrent(double seconds, int readers) throws Exception {
        Set<Long> alive = ConcurrentHashMap.newKeySet(), freed = ConcurrentHashMap.newKeySet();
        AtomicLong next = new AtomicLong(1);
        for (int i = 0; i < 256; i++) alive.add(next.getAndIncrement());
        AtomicBoolean stop = new AtomicBoolean();
        long[] bad = new long[1], reads = new long[1];
        List<Thread> threads = new ArrayList<>();
        for (int r = 0; r < readers; r++) {
            int seed = r;
            threads.add(new Thread(() -> {
                Random random = new Random(seed);
                List<Long> took = new ArrayList<>();
                while (!stop.get()) {
                    int slot = BlockEpoch.pin();
                    if (slot < 0) continue;
                    took.clear();
                    for (Long address : alive) {
                        if (random.nextInt(8) == 0) took.add(address);
                        if (took.size() == 16) break;
                    }
                    for (int n = random.nextInt(500); n > 0; n--) Thread.onSpinWait();
                    for (Long address : took) {
                        reads[0]++;
                        if (freed.contains(address)) bad[0]++;
                    }
                    BlockEpoch.unpin(slot);
                }
            }));
        }
        threads.add(new Thread(() -> {
            Random random = new Random(7);
            while (!stop.get()) {
                Long victim = null;
                for (Long address : alive) {
                    if (random.nextInt(32) == 0) {
                        victim = address;
                        break;
                    }
                }
                if (victim != null && alive.remove(victim)) {
                    BlockEpoch.defer(victim);
                    alive.add(next.getAndIncrement());
                }
                if (random.nextInt(4) == 0) BlockEpoch.release(freed::add);
            }
        }));
        threads.forEach(Thread::start);
        Thread.sleep((long) (seconds * 1000));
        stop.set(true);
        for (Thread t : threads) t.join();
        BlockEpoch.release(freed::add);
        System.out.printf("BlockEpochTest concurrent, %d readers: %d reads, %d frees, %d waiting, %d freed while pinned%n", readers, reads[0], freed.size(), BlockEpoch.waiting(), bad[0]);
        check(bad[0] == 0, "concurrent: " + bad[0] + " addresses were freed while a reader that took them was pinned");
        check(freed.size() > 100 && BlockEpoch.waiting() == 0, "concurrent: frees did not get through after the readers stopped");
    }
}
