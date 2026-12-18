package rustcore.free;

import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Thread-local reentrant LEAF read/write lock counter for one region thread; owner thread only.
 * Acquires each underlying lock kind at most once and tracks nested holds locally. */
public final class LeafDepth {
    public interface Hooks {
        /** Called before taking an outer read or write hold (pauses cells first). */
        void beforeOuter();

        /** Called after every write acquisition, nested or not. */
        void wrote();

        /** Called before releasing read holds to upgrade to a write lock. */
        void upgrade();
    }

    private final ReentrantReadWriteLock.ReadLock read;
    private final ReentrantReadWriteLock.WriteLock write;
    private final Hooks hooks;
    private int reads, writes;
    public long outer, nested;

    public LeafDepth(ReentrantReadWriteLock lock, Hooks hooks) {
        this.read = lock.readLock();
        this.write = lock.writeLock();
        this.hooks = hooks;
    }

    /** Acquires a read hold (counted as nested write if already holding write). */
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

    /** Releases one read hold and acquires a write hold without invoking beforeOuter. */
    public void readToWrite() {
        if (writes > 0) return;
        if (reads > 0 && --reads == 0) read.unlock();
        write(false);
    }

    public void write(boolean hold) {
        if (writes > 0) {
            writes++;
            nested++;
            hooks.wrote();
            return;
        }
        if (reads > 0) {
            // Upgrade fallback: release reads, acquire write, then re-acquire reads under write.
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

    /** Releases one write hold if held, otherwise one read hold. */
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

    /** Releases all holds and returns the total leaked hold count. */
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

    int reads() {
        return reads;
    }

    int writes() {
        return writes;
    }
}
