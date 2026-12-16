package rustcore.ordered;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Read sets (plan section 6 and 9.2). Plain program, no JUnit: java -cp core/classes/java/main;core/classes/java/test
 * rustcore.ordered.ReadSetTest [seconds]. Exit code 0 only if every check passed.
 */
public final class ReadSetTest {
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
        System.out.println(FAILED.isEmpty() ? "ReadSetTest ALL PASSED" : "ReadSetTest FAILED " + FAILED);
        System.exit(FAILED.isEmpty() ? 0 : 1);
    }

    public static void run(double seconds) throws Exception {
        basics();
        concurrent(seconds, 1);
        concurrent(seconds, 3);
    }

    static void basics() {
        long[] v = new long[MAXV];
        ReadSet.Versions fake = a -> v[(int) a];
        ReadSet r = new ReadSet();
        check(!r.valid(fake, 1), "an empty set is never valid");
        for (int i = 0; i < ReadSet.MAX; i++) check(r.add(i, v[i] = 100 + i), "add " + i);
        check(!r.add(99, 1), "a 17th pair is refused");
        check(!r.valid(fake, 0), "a full set that refused a pair is never valid");
        r.clear();
        for (int i = 0; i < 4; i++) r.add(i, v[i]);
        r.generation(7);
        check(!r.valid(fake, 8), "another table generation is a change");
        check(!r.valid(fake, 7), "a failed set stays failed (versions never repeat)");
        r.clear();
        for (int i = 0; i < 4; i++) r.add(i, v[i]);
        r.generation(7);
        check(r.valid(fake, 7), "unchanged is valid");
        long compared = r.compared();
        check(r.valid(fake, 7) && r.compared() == compared, "a second check without any epoch raise does not compare");
        v[2]++;
        BlockEpoch.bump();
        check(!r.valid(fake, 7), "a change with its epoch raise is seen");
        r.clear();
        for (int i = 0; i < 4; i++) r.add(i, v[i]);
        r.generation(7);
        check(r.valid(fake, 7), "valid again after clear and new reads");
        v[9]++;
        BlockEpoch.bump();
        check(r.valid(fake, 7) && r.compared() > compared, "a change elsewhere: compared, still valid");
        r.add(9, v[9]);
        v[9]++;
        check(!r.valid(fake, 7), "a pair added after the last check is compared, even without an epoch raise");
    }

    static final int MAXV = 64;

    /**
     * Writers change fake copy versions (state, then version, then epoch raise, then the "done" marker, like PathColumn). Readers take
     * read sets and check them; whenever a change of one of their copies was done before the check started, the check must fail.
     */
    static void concurrent(double seconds, int writers) throws Exception {
        AtomicLongArray version = new AtomicLongArray(MAXV), done = new AtomicLongArray(MAXV);
        AtomicLong unique = new AtomicLong(1);
        for (int i = 0; i < MAXV; i++) {
            long v = unique.getAndIncrement();
            version.set(i, v);
            done.set(i, v);
        }
        AtomicBoolean stop = new AtomicBoolean();
        long[] missed = new long[1], checks = new long[1], fails = new long[1];
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            int seed = w;
            threads.add(new Thread(() -> {
                Random random = new Random(seed);
                while (!stop.get()) {
                    int k = random.nextInt(MAXV);
                    long v;
                    // Versions of one copy only grow here, so "done > seen" means a change after the read.
                    synchronized (done) {
                        v = unique.getAndIncrement();
                        version.set(k, v);
                    }
                    BlockEpoch.bump();
                    synchronized (done) {
                        if (done.get(k) < v) done.set(k, v);
                    }
                    for (int n = random.nextInt(200); n > 0; n--) Thread.onSpinWait();
                }
            }));
        }
        threads.add(new Thread(() -> {
            Random random = new Random(99);
            ReadSet r = new ReadSet();
            ReadSet.Versions now = a -> version.get((int) a);
            int[] which = new int[ReadSet.MAX];
            long[] seen = new long[ReadSet.MAX];
            while (!stop.get()) {
                r.clear();
                int n = 1 + random.nextInt(ReadSet.MAX);
                for (int i = 0; i < n; i++) {
                    which[i] = random.nextInt(MAXV);
                    seen[i] = version.get(which[i]);
                    r.add(which[i], seen[i]);
                }
                r.generation(3);
                for (int t = 0; t < 50; t++) {
                    boolean changedBefore = false;
                    for (int i = 0; i < n; i++) changedBefore |= done.get(which[i]) > seen[i];
                    boolean ok = r.valid(now, 3);
                    checks[0]++;
                    if (!ok) fails[0]++;
                    if (ok && changedBefore) missed[0]++;
                    if (!ok) break;
                }
            }
        }));
        threads.forEach(Thread::start);
        Thread.sleep((long) (seconds * 1000));
        stop.set(true);
        for (Thread t : threads) t.join();
        System.out.printf("ReadSetTest concurrent, %d writers: %d checks, %d found a change, %d missed%n", writers, checks[0], fails[0], missed[0]);
        check(missed[0] == 0, "concurrent " + writers + ": " + missed[0] + " changes were not seen");
        check(checks[0] > 1000 && fails[0] > 0, "concurrent " + writers + ": the test did not exercise both outcomes");
    }
}
