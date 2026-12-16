package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A6 (LeafDepth): random nested LEAF calls, with throws (calls whose unlock never comes) and the release at the end of a unit, run on
 * LeafDepth and on a copy of the old code (Threads.leafRead / leafReadToWrite / writeLock / leafUnlock / leafRelease on its own lock).
 * After every call: LeafDepth's counts equal the old lock's hold counts of the thread, the lock is held in the same kinds (what other
 * threads see), and the hooks ran in the same order. Then several threads on one lock check that writers stay exclusive.
 */
final class LeafDepthTest {
    private LeafDepthTest() {}

    /** The old code of Threads, on its own lock, with the same hooks. */
    static final class Old {
        final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        final ReentrantReadWriteLock.ReadLock r = lock.readLock();
        final ReentrantReadWriteLock.WriteLock w = lock.writeLock();
        final List<String> events;

        Old(List<String> events) {
            this.events = events;
        }

        void read() {
            if (w.isHeldByCurrentThread()) {
                w.lock();
                return;
            }
            if (lock.getReadHoldCount() == 0) events.add("outer");
            r.lock();
        }

        void readToWrite() {
            if (w.isHeldByCurrentThread()) return;
            if (lock.getReadHoldCount() > 0) r.unlock();
            write(false);
        }

        void write(boolean hold) {
            if (!w.isHeldByCurrentThread()) {
                int reads = lock.getReadHoldCount();
                if (reads > 0) {
                    events.add("upgrade");
                    for (int i = 0; i < reads; i++) r.unlock();
                    w.lock();
                    for (int i = 0; i < reads; i++) r.lock();
                    events.add("wrote");
                    return;
                }
                if (hold) events.add("outer");
            }
            w.lock();
            events.add("wrote");
        }

        void unlock() {
            if (w.isHeldByCurrentThread()) w.unlock();
            else if (lock.getReadHoldCount() > 0) r.unlock();
        }

        int release() {
            int n = 0;
            while (w.isHeldByCurrentThread()) {
                w.unlock();
                n++;
            }
            while (lock.getReadHoldCount() > 0) {
                r.unlock();
                n++;
            }
            return n;
        }
    }

    static LeafDepth.Hooks hooks(List<String> events) {
        return new LeafDepth.Hooks() {
            @Override
            public void beforeOuter() {
                events.add("outer");
            }

            @Override
            public void wrote() {
                events.add("wrote");
            }

            @Override
            public void upgrade() {
                events.add("upgrade");
            }
        };
    }

    static final LeafDepth.Hooks NOOP = new LeafDepth.Hooks() {
        @Override
        public void beforeOuter() {}

        @Override
        public void wrote() {}

        @Override
        public void upgrade() {}
    };

    static void run(long seed, int steps) {
        Random random = new Random(seed);
        List<String> oldEvents = new ArrayList<>(), newEvents = new ArrayList<>();
        Old old = new Old(oldEvents);
        ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        LeafDepth d = new LeafDepth(lock, hooks(newEvents));
        int units = 0, leaks = 0, maxDepth = 0;
        for (int step = 0; step < steps; step++) {
            int what = random.nextInt(100);
            String op;
            if (what < 30) {
                op = "read";
                old.read();
                d.read();
            } else if (what < 40) {
                op = "readToWrite";
                // As the mixins do: right after a read of the same call.
                old.read();
                d.read();
                old.readToWrite();
                d.readToWrite();
            } else if (what < 55) {
                op = "write";
                old.write(true);
                d.write(true);
            } else if (what < 90) {
                op = "unlock";
                old.unlock();
                d.unlock();
            } else if (what < 95) {
                // A throw: nothing more runs until the unit ends.
                op = "release";
                int a = old.release(), b = d.release();
                check(a == b, "leaf " + seed + " step " + step + ": release counts " + a + " vs " + b);
                leaks += b;
                units++;
            } else {
                op = "unlock-extra";
                // An unlock without a hold (a RETURN after a release) does nothing in both.
                old.unlock();
                d.unlock();
            }
            int oldW = old.lock.getWriteHoldCount(), oldR = old.lock.getReadHoldCount();
            maxDepth = Math.max(maxDepth, oldW + oldR);
            String at = "leaf " + seed + " step " + step + " " + op;
            check(d.writes() == oldW && d.reads() == oldR, at + ": counts w" + d.writes() + " r" + d.reads() + " vs old w" + oldW + " r" + oldR);
            check(lock.isWriteLocked() == old.lock.isWriteLocked(), at + ": write lock held differs");
            check((lock.getReadLockCount() > 0) == (old.lock.getReadLockCount() > 0), at + ": read lock held differs");
            check(lock.getWriteHoldCount() <= 1 && lock.getReadHoldCount() <= 1, at + ": lock taken more than once");
            check(d.held() == old.w.isHeldByCurrentThread() && d.heldAny() == (oldW + oldR > 0), at + ": held/heldAny differ");
            check(oldEvents.equals(newEvents), at + ": hooks differ " + oldEvents + " vs " + newEvents);
            if (!ModelTest.FAILED.isEmpty()) return;
            oldEvents.clear();
            newEvents.clear();
        }
        old.release();
        d.release();
        check(!lock.isWriteLocked() && lock.getReadLockCount() == 0, "leaf " + seed + ": lock still held at the end");
        System.out.printf("leaf seed %d: %d steps, %d releases (%d holds given back), deepest %d, outer %d nested %d%n", seed, steps, units, leaks, maxDepth, d.outer, d.nested);
    }

    /** Threads on one lock, each with its own LeafDepth: inside a write nobody else is inside; readers never see a writer. */
    static void exclusive(long seed, int threads, int steps) throws InterruptedException {
        ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        AtomicInteger writers = new AtomicInteger(), readers = new AtomicInteger();
        List<Thread> all = new ArrayList<>();
        for (int n = 0; n < threads; n++) {
            Random random = new Random(seed * 31 + n);
            Thread t = new Thread(() -> {
                LeafDepth d = new LeafDepth(lock, NOOP);
                for (int i = 0; i < steps; i++) {
                    boolean write = random.nextInt(4) == 0;
                    int depth = 1 + random.nextInt(3);
                    if (write) d.write(true);
                    else d.read();
                    for (int k = 1; k < depth; k++) d.read();
                    if (write) {
                        check(writers.incrementAndGet() == 1 && readers.get() == 0, "leaf exclusive: a writer is not alone");
                        ModelTest.work(random);
                        writers.decrementAndGet();
                    } else {
                        readers.incrementAndGet();
                        check(writers.get() == 0, "leaf exclusive: a reader sees a writer");
                        ModelTest.work(random);
                        readers.decrementAndGet();
                    }
                    if (random.nextInt(10) == 0) {
                        d.release();
                    } else {
                        for (int k = 0; k < depth; k++) d.unlock();
                    }
                    check(!d.heldAny(), "leaf exclusive: holds left after the call");
                }
            });
            all.add(t);
            t.start();
        }
        for (Thread t : all) t.join();
        check(!lock.isWriteLocked() && lock.getReadLockCount() == 0, "leaf exclusive: lock still held at the end");
        System.out.printf("leaf exclusive seed %d: %d threads x %d calls%n", seed, threads, steps);
    }
}
