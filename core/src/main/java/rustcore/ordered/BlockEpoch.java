package rustcore.ordered;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.LongConsumer;

/** Epoch-based reclamation and versioning for native section copies: pin before capturing
 * addresses, unpublish before deferring, and hold pins through all reads and validation. */
public final class BlockEpoch {
    private static final AtomicLong NOW = new AtomicLong();
    public static final int PINS = 512;
    private static final AtomicLongArray PINNED = new AtomicLongArray(PINS);
    private static final Object DEFERRED_LOCK = new Object();
    private static long[] deferredAt = new long[64], deferredAddress = new long[64];
    private static int deferred;

    private BlockEpoch() {}

    public static long now() {
        return NOW.get();
    }

    public static void bump() {
        NOW.incrementAndGet();
    }

    /** Non-blocking pin; returns -1 when all PINS slots are busy (caller must not capture addresses). */
    public static int pin() {
        int start = (int) (Thread.currentThread().getId() * 0x9E3779B1L >>> 7) & (PINS - 1);
        for (int n = 0; n < PINS; n++) {
            int slot = (start + n) & (PINS - 1);
            long p = NOW.get();
            if (PINNED.get(slot) != 0 || !PINNED.compareAndSet(slot, 0, p + 1)) continue;
            for (long again; (again = NOW.get()) != p; p = again) PINNED.set(slot, again + 1);
            return slot;
        }
        return -1;
    }

    public static long pinnedAt(int slot) {
        return PINNED.get(slot) - 1;
    }

    public static void unpin(int slot) {
        if (slot >= 0) PINNED.set(slot, 0);
    }

    public static long oldestPin() {
        long oldest = Long.MAX_VALUE;
        for (int i = 0; i < PINS; i++) {
            long v = PINNED.get(i);
            if (v != 0 && v - 1 < oldest) oldest = v - 1;
        }
        return oldest;
    }

    /** Defers freeing an unreachable copy until all older pins exit, bumping the epoch first. */
    public static void defer(long address) {
        if (address == 0) return;
        synchronized (DEFERRED_LOCK) {
            bump();
            long at = NOW.get();
            if (deferred == deferredAt.length) {
                deferredAt = java.util.Arrays.copyOf(deferredAt, deferred * 2);
                deferredAddress = java.util.Arrays.copyOf(deferredAddress, deferred * 2);
            }
            deferredAt[deferred] = at;
            deferredAddress[deferred++] = address;
        }
    }

    /** Frees all deferred addresses no active pin can reach; thread-safe. */
    public static int release(LongConsumer free) {
        synchronized (DEFERRED_LOCK) {
            if (deferred == 0) return 0;
            long oldest = oldestPin();
            int kept = 0, freed = 0;
            for (int i = 0; i < deferred; i++) {
                if (oldest >= deferredAt[i]) {
                    free.accept(deferredAddress[i]);
                    freed++;
                } else {
                    deferredAt[kept] = deferredAt[i];
                    deferredAddress[kept++] = deferredAddress[i];
                }
            }
            deferred = kept;
            return freed;
        }
    }

    public static int waiting() {
        synchronized (DEFERRED_LOCK) {
            return deferred;
        }
    }
}
