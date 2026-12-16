package rustcore.free;

import static rustcore.free.ModelTest.check;

/**
 * Item 10: the Server thread's wait for the regions (Patience) ends as a stall only after the limit without progress (or the cap), keeps
 * waiting as long as there is progress, however long, and notes a long wait once per note period.
 */
final class PatienceTest {
    private static final long S = 1_000_000_000L;

    private PatienceTest() {}

    static void run() {
        Patience p = new Patience(60 * S, 10 * S, 600 * S);
        // A hang: nothing changes. Exactly the limit still waits, past it is a stall (as the fixed 60 s limit before).
        p.begin(7, 1000 * S);
        check(p.check(7, 1005 * S) == Patience.Verdict.WAIT, "patience: 5 s waits");
        check(p.check(7, 1010 * S) == Patience.Verdict.NOTE, "patience: a note at 10 s");
        check(p.check(7, 1011 * S) == Patience.Verdict.WAIT, "patience: one note per period");
        check(p.check(7, 1060 * S) != Patience.Verdict.STALLED, "patience: exactly the limit is no stall");
        check(p.check(7, 1061 * S) == Patience.Verdict.STALLED && !p.capped(), "patience: 61 s without progress is a stall");
        check(p.idle(1061 * S) == 61 * S && p.changes() == 0, "patience: idle since the start");
        // A busy region: the signature grows every second for 5 minutes, then stops.
        p.begin(0, 0);
        int notes = 0;
        long sig = 0;
        for (long t = 1; t <= 300; t++) {
            sig += 25_000;
            Patience.Verdict v = p.check(sig, t * S);
            check(v != Patience.Verdict.STALLED, "patience: progress at " + t + " s is no stall");
            if (v == Patience.Verdict.NOTE) notes++;
        }
        check(notes == 30, "patience: a note every 10 s while busy, " + notes);
        check(p.check(sig, 360 * S) != Patience.Verdict.STALLED, "patience: 60 s after the last progress still waits");
        check(p.check(sig, 361 * S) == Patience.Verdict.STALLED && !p.capped(), "patience: 61 s after the last progress is a stall");
        check(p.waited(361 * S) == 361 * S && p.idle(361 * S) == 61 * S && p.changes() == 300, "patience: waited, idle and changes");
        // Progress that never ends still meets the cap.
        p.begin(0, 0);
        Patience.Verdict last = Patience.Verdict.WAIT;
        long t = 0;
        while (last != Patience.Verdict.STALLED && t < 1000) {
            t++;
            last = p.check(t, t * S);
        }
        check(last == Patience.Verdict.STALLED && p.capped() && t == 601, "patience: the cap ends a busy wait at 600 s, " + t);
        // No cap, no notes.
        Patience q = new Patience(60 * S, 0, 0);
        q.begin(0, 0);
        boolean any = false;
        for (long u = 1; u <= 5000; u++) any |= q.check(u, u * S) != Patience.Verdict.WAIT;
        check(!any, "patience: no cap and no notes: only WAIT while busy");
        // A signature that goes back down is still a change (counters summed over regions that come and go).
        q.begin(100, 0);
        check(q.check(40, 50 * S) == Patience.Verdict.WAIT && q.check(40, 100 * S) == Patience.Verdict.WAIT, "patience: a lower signature is progress");
        check(q.check(40, 111 * S) == Patience.Verdict.STALLED, "patience: then 61 s without change is a stall");
        boolean threw = false;
        try {
            new Patience(0, 0, 0);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "patience: a limit of 0 is refused");
        System.out.println("patience done");
    }
}
