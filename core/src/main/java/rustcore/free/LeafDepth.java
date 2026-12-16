package rustcore.free;

import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A6: the LEAF holds of one region thread, counted on that thread instead of taken again on the read/write lock (rustcore.free.Threads,
 * mc1201). Only the thread that owns it uses it.
 *
 * <p>{@code reads} and {@code writes} are the hold counts the lock itself kept for this thread before (getReadHoldCount and the write hold
 * count), changed by the same rules at the same calls. The lock is held at most once per kind: the write lock while writes &gt; 0, a read
 * lock while reads &gt; 0. Every acquisition this skips was reentrant (a nested read inside a read or a write of this thread, a nested
 * write inside a write), and a reentrant acquisition of a non-fair ReentrantReadWriteLock never waits; other threads only see whether
 * this thread holds a kind, not how often. So every wait and every exclusion stays where it was, and the upgrade fallback (a write asked
 * while only reads are held) is the same code as before.
 */
public final class LeafDepth {
    /** What the old code did around the lock, given by the caller. */
    public interface Hooks {
        /** Before the first hold of this thread is taken (an outer read, or a write asked with hold): the cells stand still first. */
        void beforeOuter();

        /** After every write acquisition, nested or not (ISOLATE marks the unit). */
        void wrote();

        /** A write asked while only read holds exist, before they are given back for it. */
        void upgrade();
    }

    private final ReentrantReadWriteLock.ReadLock read;
    private final ReentrantReadWriteLock.WriteLock write;
    private final Hooks hooks;
    /** Hold counts of this thread, as the lock kept them before (see the class comment). */
    private int reads, writes;
    /** Counters for the report: acquisitions that took the lock, and those that were only counted here. Written by the owner thread only. */
    public long outer, nested;

    public LeafDepth(ReentrantReadWriteLock lock, Hooks hooks) {
        this.read = lock.readLock();
        this.write = lock.writeLock();
        this.hooks = hooks;
    }

    /** Threads.leafRead: inside a write this was a reentrant write, inside a read a reentrant read; else the read lock. */
    public void read() {
        if (writes > 0) {
            writes++;
            nested++;
            return;
        }
        if (reads > 0) {
            reads++;
            nested++;
            return;
        }
        hooks.beforeOuter();
        read.lock();
        reads = 1;
        outer++;
    }

    /** Threads.leafReadToWrite: one read hold is given back (the lock if it was the last), then a write without the cell hold. */
    public void readToWrite() {
        if (writes > 0) return;
        if (reads > 0 && --reads == 0) read.unlock();
        write(false);
    }

    /** Threads.writeLock. */
    public void write(boolean hold) {
        if (writes > 0) {
            writes++;
            nested++;
            hooks.wrote();
            return;
        }
        if (reads > 0) {
            // The upgrade fallback of the old code: the reads are given back, the write lock taken and the reads taken again under it.
            hooks.upgrade();
            int r = reads;
            reads = 0;
            read.unlock();
            write.lock();
            writes = 1;
            read.lock();
            reads = r;
            outer++;
            hooks.wrote();
            return;
        }
        if (hold) hooks.beforeOuter();
        write.lock();
        writes = 1;
        outer++;
        hooks.wrote();
    }

    /** Threads.leafUnlock: a write hold if there is one, else a read hold, else nothing. */
    public void unlock() {
        if (writes > 0) {
            if (--writes == 0) write.unlock();
        } else if (reads > 0) {
            if (--reads == 0) read.unlock();
        }
    }

    public boolean held() {
        return writes > 0;
    }

    public boolean heldAny() {
        return writes > 0 || reads > 0;
    }

    /** Threads.leafRelease: every hold is given back; returns how many there were (the old code counted each one as a leak). */
    public int release() {
        int n = writes + reads;
        if (n == 0) return 0;
        if (writes > 0) {
            writes = 0;
            write.unlock();
        }
        if (reads > 0) {
            reads = 0;
            read.unlock();
        }
        return n;
    }

    /** For the tests: the hold counts. */
    int reads() {
        return reads;
    }

    int writes() {
        return writes;
    }
}
