package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WATCHDOG: the per-region stall detector (Stall) reports each stalled tick exactly once and its end once, never a short tick, and
 * Gate.describe names who a stalled region thread waits for.
 */
final class StallTest {
    private static final long S = 1_000_000_000L;

    private StallTest() {}

    static void run() throws InterruptedException {
        verdicts();
        threads();
        describe();
        System.out.println("stall done");
    }

    /** The verdicts on a hand-driven clock. */
    private static void verdicts() {
        Stall st = new Stall(10 * S);
        Stall.Slot s = new Stall.Slot();
        Object a = "region A", b = "region B";
        check(st.check(s, 5 * S) == Stall.Verdict.NONE, "stall: idle slot is no stall");
        s.begin(a, 100 * S);
        check(st.check(s, 105 * S) == Stall.Verdict.NONE, "stall: 5 s is no stall");
        check(st.check(s, 110 * S) == Stall.Verdict.NONE, "stall: exactly the limit is no stall");
        check(st.check(s, 111 * S) == Stall.Verdict.STALLED, "stall: 11 s is a stall");
        check(s.reportedWhat() == a, "stall: reports what the tick ran");
        check(st.check(s, 112 * S) == Stall.Verdict.NONE, "stall: reported once, not again");
        check(st.check(s, 500 * S) == Stall.Verdict.NONE, "stall: still once after 400 s more");
        s.end();
        check(st.check(s, 501 * S) == Stall.Verdict.ENDED, "stall: the end of a reported stall is reported");
        check(s.endedAfter() == 401 * S, "stall: its length, " + s.endedAfter());
        check(st.check(s, 502 * S) == Stall.Verdict.NONE, "stall: the end once");
        // A reported tick that ended and a new tick began before the monitor looked: the end first, then the new tick on its own.
        s.begin(a, 600 * S);
        check(st.check(s, 620 * S) == Stall.Verdict.STALLED, "stall: second stall reported");
        s.end();
        s.begin(b, 621 * S);
        check(st.check(s, 622 * S) == Stall.Verdict.ENDED, "stall: back-to-back tick: the old one ended");
        check(st.check(s, 625 * S) == Stall.Verdict.NONE, "stall: the new tick is not a stall yet");
        check(st.check(s, 640 * S) == Stall.Verdict.STALLED && s.reportedWhat() == b, "stall: the new tick stalls on its own");
        // A begin at nanoTime 0 still counts as running.
        Stall.Slot z = new Stall.Slot();
        z.begin(a, 0);
        check(z.began() != 0, "stall: a tick that began at nanoTime 0 is running");
        // Limit 0: off.
        Stall off = new Stall(0);
        Stall.Slot o = new Stall.Slot();
        o.begin(a, 1);
        check(off.check(o, 1000 * S) == Stall.Verdict.NONE, "stall: limit 0 never reports");
        check(st.period() == S && new Stall(200_000_000L).period() == 100_000_000L, "stall: period between 100 ms and 1 s");
    }

    /** Real threads: many short ticks never stall; one long tick stalls once and ends once. */
    private static void threads() throws InterruptedException {
        Stall st = new Stall(200_000_000L);
        Stall.Slot quick = new Stall.Slot(), slow = new Stall.Slot();
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch slowEnd = new CountDownLatch(1);
        Thread q = new Thread(() -> {
            while (!stop.get()) {
                quick.begin("quick", System.nanoTime());
                for (int i = 0; i < 1000; i++) Thread.onSpinWait();
                quick.end();
            }
        }, "stall-quick");
        Thread w = new Thread(() -> {
            slow.begin("slow", System.nanoTime());
            try {
                slowEnd.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            slow.end();
        }, "stall-slow");
        q.setDaemon(true);
        w.setDaemon(true);
        q.start();
        w.start();
        AtomicInteger quickStalls = new AtomicInteger(), slowStalls = new AtomicInteger(), slowEnds = new AtomicInteger();
        long wall0 = System.nanoTime(), load0 = LoadClock.now();
        long end = System.nanoTime() + 1_500_000_000L;
        boolean released = false;
        while (System.nanoTime() < end) {
            long now = System.nanoTime();
            if (st.check(quick, now) == Stall.Verdict.STALLED) quickStalls.incrementAndGet();
            Stall.Verdict v = st.check(slow, now);
            if (v == Stall.Verdict.STALLED) slowStalls.incrementAndGet();
            if (v == Stall.Verdict.ENDED) slowEnds.incrementAndGet();
            if (!released && slowStalls.get() > 0 && now > end - 700_000_000L) {
                released = true;
                slowEnd.countDown();
            }
            Thread.sleep(20);
        }
        stop.set(true);
        slowEnd.countDown();
        q.join(5000);
        w.join(5000);
        Stall.Verdict last = st.check(slow, System.nanoTime());
        if (last == Stall.Verdict.STALLED) slowStalls.incrementAndGet();
        if (last == Stall.Verdict.ENDED) slowEnds.incrementAndGet();
        boolean busy = LoadClock.ratio(wall0, load0) >= LoadClock.BUSY_WAIT;
        // The quick thread's ticks last microseconds; only a machine that starves it for 200 ms in one tick could stall it.
        check(quickStalls.get() == 0 || busy, "stall threads: short ticks are no stall, " + quickStalls.get());
        check(slowStalls.get() == 1, "stall threads: the long tick is reported once, " + slowStalls.get());
        check(slowEnds.get() == 1, "stall threads: its end is reported once, " + slowEnds.get());
    }

    /** Gate.describe: a thread that waits to enter a region names the thread that holds it, and what it holds. */
    private static void describe() throws InterruptedException {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        Land land = new Land(gate, new Clock(1000, 0), () -> {});
        land.add(Land.key(0, 0));
        land.add(Land.key(10, 0));
        List<Region> regions = land.regions();
        Region a = regions.get(0), b = regions.get(1);
        Ctx ca = new Ctx("A", false), cb = new Ctx("B", false);
        CountDownLatch aIn = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread ta = new Thread(() -> {
            if (!gate.beginTick(ca, a)) return;
            gate.beginUnit(ca);
            try {
                aIn.countDown();
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                gate.endUnit(ca);
                gate.endTick(ca);
            }
        }, "describe-A");
        Thread tb = new Thread(() -> {
            if (!gate.beginTick(cb, b)) return;
            gate.beginUnit(cb);
            try {
                gate.enter(cb, a);
            } finally {
                gate.endUnit(cb);
                gate.endTick(cb);
            }
        }, "describe-B");
        ta.setDaemon(true);
        tb.setDaemon(true);
        ta.start();
        check(aIn.await(20, TimeUnit.SECONDS), "describe: A in its unit");
        tb.start();
        long end = System.nanoTime() + 20 * S;
        while (System.nanoTime() < end && !gate.describe(cb).contains("waits ENTER")) Thread.sleep(5);
        String db = gate.describe(cb), da = gate.describe(ca);
        check(db.contains("waits ENTER [" + a + "]"), "describe: B waits to enter A: " + db);
        check(db.contains("blocked by [A]"), "describe: B is blocked by A: " + db);
        check(db.contains("holds [" + b + "]") && db.contains("A runs holding [" + a + "]"), "describe: what B and A hold: " + db);
        check(da.contains("in a unit") && da.contains("not waiting"), "describe: A runs: " + da);
        release.countDown();
        ta.join(20_000);
        tb.join(20_000);
        check(!ta.isAlive() && !tb.isAlive(), "describe: A and B end; " + gate.waits());
        String idle = gate.describe(cb);
        check(idle.contains("own null") && idle.contains("holds []"), "describe: B idle after its tick: " + idle);
        System.out.println("stall describe: " + db);
    }
}
