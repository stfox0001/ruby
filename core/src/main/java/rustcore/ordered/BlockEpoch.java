package rustcore.ordered;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.LongConsumer;

/**
 * Rises after every change of a native section copy and every free of one. A slab whose
 * last check saw the same value is still valid without looking at its read set. Frozen interface (now, bump). Owner: part A.
 *
 * <p>Additions of part A (only used with -Druby.ordered=on or audit):
 * <ul>
 * <li>Pins: whoever may still read native copies through addresses it took earlier (a LookBatch from gather to the end of its
 * fill, a loop owner from its first gather to {@code Ordered.loopEnd}, because slabs check their read sets at copy addresses)
 * holds a pin. {@link #pin()} records the epoch it started in.
 * <li>Deferred frees: native memory that a pinned reader may still reach is given to {@link #defer}, which raises the epoch, and is
 * really freed by {@link #release} only when no pin older than that raise is held.
 * </ul>
 * Why it is safe: a pin stores its epoch p, then reads the epoch again and starts over if it moved, so after {@link #pin()} returns
 * the epoch was p at a moment when the pin was already visible. A free request raises the epoch to E and is kept while any pin
 * has p &lt; E. A reader that got an address before the request holds a pin with p &lt; E; a pin with p &gt;= E was taken after
 * the memory became unreachable (the caller of defer must make it unreachable first).
 */
public final class BlockEpoch {
    private static final AtomicLong NOW = new AtomicLong();
    /** At most this many pins at once (owners and batches in flight); pin() returns -1 above it. */
    public static final int PINS = 512;
    /** epoch + 1 of each pin, 0 = free slot. */
    private static final AtomicLongArray PINNED = new AtomicLongArray(PINS);
    private static final Object DEFERRED_LOCK = new Object();
    private static long[] deferredAt = new long[64], deferredAddress = new long[64];
    private static int deferred;

    private BlockEpoch() {}

    public static long now() {
        return NOW.get();
    }

    /** Called by PathColumn after the version of a copy was written, and on every free and table change. */
    public static void bump() {
        NOW.incrementAndGet();
    }

    /**
     * Takes a pin; returns its slot, or -1 when all slots are taken (the caller then must not hand out native addresses: no batch,
     * no slab). Never blocks.
     */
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

    /** The epoch a pin started in. */
    public static long pinnedAt(int slot) {
        return PINNED.get(slot) - 1;
    }

    public static void unpin(int slot) {
        if (slot >= 0) PINNED.set(slot, 0);
    }

    /** The smallest epoch of a held pin, or Long.MAX_VALUE when none is held. */
    public static long oldestPin() {
        long oldest = Long.MAX_VALUE;
        for (int i = 0; i < PINS; i++) {
            long v = PINNED.get(i);
            if (v != 0 && v - 1 < oldest) oldest = v - 1;
        }
        return oldest;
    }

    /**
     * Native memory that nobody can reach any more, except pinned readers that took its address before. Raises the epoch, so every
     * slab check after this one looks at its read set again. The memory is freed by a later {@link #release}.
     */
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

    /** Frees (with {@code free}) every deferred address no pin can still reach; returns how many. Any thread. */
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

    /** How many frees wait. */
    public static int waiting() {
        synchronized (DEFERRED_LOCK) {
            return deferred;
        }
    }
}
