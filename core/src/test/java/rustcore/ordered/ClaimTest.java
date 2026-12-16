package rustcore.ordered;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Claim (plan 5.2): states, and that exactly one of several racing threads wins, also against cancel and reset. */
public final class ClaimTest {
    private ClaimTest() {}

    public static void main(String[] args) throws Exception {
        run();
        PayModelTest.finish();
    }

    static void run() throws Exception {
        states();
        race(8, 200_000);
        cancelRace(200_000);
        reuse(200_000);
    }

    static void states() {
        Claim c = new Claim();
        PayModelTest.check(c.state() == Claim.GATHERING, "claim: a new claim is GATHERING");
        PayModelTest.check(!c.claim(), "claim: GATHERING cannot be claimed");
        PayModelTest.check(!c.cancel(), "claim: GATHERING cannot be cancelled");
        c.publish();
        PayModelTest.check(c.state() == Claim.NEW, "claim: publish gives NEW");
        PayModelTest.check(c.claim(), "claim: NEW can be claimed");
        PayModelTest.check(!c.claim(), "claim: RUNNING cannot be claimed again");
        PayModelTest.check(!c.cancel(), "claim: RUNNING cannot be cancelled");
        boolean threw = false;
        try {
            c.reset();
        } catch (IllegalStateException e) {
            threw = true;
        }
        PayModelTest.check(threw, "claim: reset of a RUNNING claim throws");
        c.done();
        PayModelTest.check(c.idle() && c.state() == Claim.DONE, "claim: done");
        c.reset();
        PayModelTest.check(c.state() == Claim.GATHERING, "claim: reset gives GATHERING");
        c.publish();
        PayModelTest.check(c.cancel() && c.state() == Claim.CANCELLED && !c.claim(), "claim: cancel");
        c.reset();
        c.publish();
        threw = false;
        try {
            c.reset();
        } catch (IllegalStateException e) {
            threw = true;
        }
        PayModelTest.check(threw, "claim: reset of a NEW claim throws (cancel first)");
    }

    /** Many threads claim the same published job: exactly one wins, every round. */
    static void race(int threads, int rounds) throws Exception {
        Claim[] claims = new Claim[rounds];
        for (int i = 0; i < rounds; i++) {
            claims[i] = new Claim();
            claims[i].publish();
        }
        AtomicInteger[] wins = new AtomicInteger[rounds];
        for (int i = 0; i < rounds; i++) wins[i] = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        Thread[] ts = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            ts[t] = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int i = 0; i < rounds; i++) if (claims[i].claim()) wins[i].incrementAndGet();
            });
            ts[t].start();
        }
        go.countDown();
        for (Thread t : ts) t.join();
        int bad = 0;
        for (AtomicInteger w : wins) if (w.get() != 1) bad++;
        PayModelTest.check(bad == 0, "claim: " + bad + " of " + rounds + " jobs were not won exactly once by " + threads + " threads");
    }

    /** The owner cancels while a helper claims: exactly one of them succeeds. */
    static void cancelRace(int rounds) throws Exception {
        Claim[] claims = new Claim[rounds];
        for (int i = 0; i < rounds; i++) {
            claims[i] = new Claim();
            claims[i].publish();
        }
        boolean[] claimed = new boolean[rounds], cancelled = new boolean[rounds];
        CountDownLatch go = new CountDownLatch(1);
        Thread helper = new Thread(() -> {
            try {
                go.await();
            } catch (InterruptedException e) {
                return;
            }
            for (int i = 0; i < rounds; i++) claimed[i] = claims[i].claim();
        });
        helper.start();
        go.countDown();
        for (int i = rounds - 1; i >= 0; i--) cancelled[i] = claims[i].cancel();
        helper.join();
        int bad = 0;
        for (int i = 0; i < rounds; i++) if (claimed[i] == cancelled[i]) bad++;
        PayModelTest.check(bad == 0, "claim: " + bad + " of " + rounds + " cancel/claim races without exactly one winner");
    }

    /**
     * The window's reuse cycle against a helper that keeps an old reference: the helper may only ever run a job whose inputs are
     * complete. The owner writes the inputs (a round number twice) between reset and publish; the helper checks both copies.
     */
    static void reuse(int rounds) throws Exception {
        Claim c = new Claim();
        long[] input = new long[2];
        AtomicInteger torn = new AtomicInteger(), ran = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        Thread helper = new Thread(() -> {
            while (!stop.get()) {
                if (c.claim()) {
                    if (input[0] != input[1]) torn.incrementAndGet();
                    ran.incrementAndGet();
                    c.done();
                }
            }
        });
        helper.start();
        for (int r = 1; r <= rounds; r++) {
            // As Window.publish: a NEW job is cancelled, a RUNNING one waited for, then reset, written, published.
            if (!c.cancel()) while (!c.idle()) Thread.onSpinWait();
            c.reset();
            input[0] = r;
            for (int k = 0; k < 20; k++) Thread.onSpinWait();
            input[1] = r;
            c.publish();
        }
        stop.set(true);
        helper.join();
        PayModelTest.check(torn.get() == 0, "claim: helper ran " + torn.get() + " half-written jobs (of " + ran.get() + " run)");
        System.out.println("claim: reuse, helper ran " + ran.get() + " of " + rounds + " jobs, none half-written");
    }
}
