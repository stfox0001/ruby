package rustcore.ordered;

import java.lang.ref.Cleaner;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.world.entity.Entity;
import rustcore.RustCore;

/** Publishes look-ahead slab batches from the owner's entity snapshot; never waits for a running helper.
 * Each job holds its own BlockEpoch pin until done or cancelled; never reuse busy slots or read slabs after end(). */
final class Window {
    static final int AHEAD = 64, BATCH = LookBatch.MAX_ITEMS, RING = 4;
    private static final int SEEK = 16;
    static final long BYTES = (long) RING * BATCH * (1024 + 256) + RING * LookBatch.NATIVE_BYTES + 16 * 1024;
    private static final Cleaner CLEANER = Cleaner.create();
    static volatile boolean broken;
    private static volatile boolean capWarned;
    private Cleaner.Cleanable cleanable;
    private boolean retired;

    final Ordered.Owner owner;
    LookBatch[] batches = new LookBatch[0];
    private final int[] batchNo = new int[RING];
    private Slab[] slabs;
    private final boolean[] added = new boolean[RING * BATCH];
    private Entity[] walk = new Entity[256];
    private int size, cursor, current, nextBatch, counted, checked;
    private int pin = -1;

    private long loops, gathered, published, items, busy, notReady, inline, hits, changed;

    private Window(Ordered.Owner owner) {
        this.owner = owner;
        Arrays.fill(batchNo, -1);
    }

    /** Tracks native allocations for Cleaner cleanup; must not retain Window or Owner. */
    static final class Natives {
        private long[] addresses = new long[RING * BATCH + 2 * RING];
        private int count;

        synchronized void add(long address) {
            if (count == addresses.length) addresses = Arrays.copyOf(addresses, count * 2);
            addresses[count++] = address;
        }

        /** Defers freeing via BlockEpoch so any in-flight helper batch finishes first. */
        synchronized void free() {
            for (int i = 0; i < count; i++) BlockEpoch.defer(addresses[i]);
            count = 0;
        }
    }

    static Window make(Ordered.Owner o) {
        return broken ? null : new Window(o);
    }

    private boolean ready() {
        if (slabs != null) return true;
        if (retired) return false;
        if (!PayModel.reserve(BYTES)) {
            if (!capWarned) {
                capWarned = true;
                RustCore.LOG.warn("[ruby] ordered: the memory cap of {} MB is reached, crowded loops get no new window (-Druby.ordered.maxMB)", PayModel.MAX_BYTES >> 20);
            }
            return false;
        }
        Natives natives = new Natives();
        LookBatch[] r = new LookBatch[RING];
        for (int i = 0; i < RING; i++) (r[i] = new LookBatch()).natives = natives;
        Slab[] s = new Slab[RING * BATCH];
        for (int i = 0; i < s.length; i++) {
            (s[i] = new Slab()).natives = natives;
            s[i].pay = owner.pay;
        }
        cleanable = CLEANER.register(owner, () -> {
            natives.free();
            PayModel.release(BYTES);
        });
        batches = r;
        slabs = s;
        return true;
    }

    /** Snapshots entities for a loop, pins BlockEpoch, and publishes initial look-ahead batches. */
    boolean start(Iterable<? extends Entity> entities) {
        if (broken) return false;
        long t0 = System.nanoTime();
        size = 0;
        for (Entity e : entities) {
            if (size == walk.length) walk = Arrays.copyOf(walk, size * 2);
            walk[size++] = e;
        }
        if (size < PayModel.MIN_WINDOW || !ready()) {
            Arrays.fill(walk, 0, size, null);
            size = 0;
            return false;
        }
        pin = BlockEpoch.pin();
        if (pin < 0) {
            Arrays.fill(walk, 0, size, null);
            size = 0;
            return false;
        }
        loops++;
        cursor = current = counted = checked = -1;
        nextBatch = 0;
        Arrays.fill(batchNo, -1);
        owner.pay.spent(Kind.SLAB, System.nanoTime() - t0);
        try {
            Helpers.register(this);
            int want = Math.min(size - 1, AHEAD) / BATCH;
            while (nextBatch <= want) publish(nextBatch++);
        } catch (RuntimeException | Error t) {
            // Release pin and batches here because loopEnd will not run if start() throws.
            end();
            throw t;
        }
        return true;
    }

    /** Advances the snapshot cursor to entity e and publishes batches up to AHEAD entities ahead. */
    void before(Entity e) {
        int i = cursor + 1, limit = Math.min(size, i + SEEK);
        while (i < limit && walk[i] != e) i++;
        if (i >= limit) {
            current = -1;
            return;
        }
        cursor = current = i;
        int want = Math.min(size - 1, i + AHEAD) / BATCH;
        while (nextBatch <= want) publish(nextBatch++);
    }

    private void publish(int k) {
        int slot = k % RING;
        LookBatch b = batches[slot];
        Claim c = b.claim();
        if (c.cancel()) cancelled(b);
        if (!c.idle()) {
            busy++;
            return;
        }
        batchNo[slot] = -1;
        PayModel pay = owner.pay;
        if (!pay.kindOn(Kind.SLAB)) return;
        long t0 = System.nanoTime();
        // Pin before gathering native addresses because the batch may outlive this loop.
        int batchPin = BlockEpoch.pin();
        if (batchPin < 0) return;
        b.reset();
        if (b.pin >= 0) unpin(b);
        b.pin = batchPin;
        gathered++;
        int base = slot * BATCH;
        Ordered.precompute(true);
        try {
            for (int j = 0; j < BATCH; j++) {
                int index = k * BATCH + j;
                if (index >= size) {
                    added[base + j] = false;
                    continue;
                }
                Entity e = walk[index];
                added[base + j] = !e.isRemoved() && b.addSlab(e, slabs[base + j]);
            }
        } finally {
            Ordered.precompute(false);
        }
        if (b.size() > 0) {
            batchNo[slot] = k;
            items += b.size();
            published++;
            c.publish();
            Helpers.published();
        } else {
            unpin(b);
        }
        pay.spent(Kind.SLAB, System.nanoTime() - t0);
    }

    /** Returns the valid precomputed slab for the current entity (running an unclaimed batch inline), or null. */
    Slab slab(Entity e) {
        int i = current;
        if (i < 0 || walk[i] != e) return null;
        int k = i / BATCH, slot = k % RING, at = slot * BATCH + i % BATCH;
        if (batchNo[slot] != k || !added[at] || broken) return null;
        PayModel pay = owner.pay;
        LookBatch b = batches[slot];
        Claim c = b.claim();
        if (c.state() == Claim.NEW && pay.kindOn(Kind.SLAB) && c.claim()) {
            Helpers.claimed();
            long t0 = System.nanoTime();
            Helpers.run(b);
            pay.spent(Kind.SLAB, System.nanoTime() - t0);
            inline++;
        }
        boolean first = counted != i;
        counted = i;
        if (c.state() != Claim.DONE || broken) {
            if (first) {
                notReady++;
                pay.miss(Kind.SLAB, PayModel.MISS_NOT_READY, -1);
            }
            return null;
        }
        Slab s = slabs[at];
        // Check once per entity tick for replaced section containers (which do not bump versions).
        if (checked != i) {
            checked = i;
            if (!s.sectionsCurrent()) s.reads.broken();
        }
        if (!s.valid()) {
            if (first) {
                changed++;
                pay.miss(Kind.SLAB, PayModel.MISS_CHANGED, -1);
            }
            return null;
        }
        if (first) hits++;
        return s;
    }

    /** Cancels unclaimed batches, drops chunk refs, and unpins the loop; in-flight helpers finish on their own pin. */
    void end() {
        long t0 = System.nanoTime();
        for (LookBatch b : batches) {
            Claim c = b.claim();
            if (c.cancel()) cancelled(b);
            else if (c.state() == Claim.GATHERING) unpin(b);
            if (c.idle()) b.dropKeep();
        }
        if (slabs != null) for (Slab s : slabs) s.forget();
        Helpers.unregister(this);
        owner.pay.spent(Kind.SLAB, System.nanoTime() - t0);
        if (pin >= 0) BlockEpoch.unpin(pin);
        pin = -1;
        Arrays.fill(walk, 0, size, null);
        size = 0;
        cursor = current = counted = checked = -1;
    }

    /** Defers native memory cleanup and releases budget when an owner retires outside a loop. */
    void retire() {
        retired = true;
        if (cleanable != null) cleanable.clean();
        cleanable = null;
        slabs = null;
        batches = new LookBatch[0];
    }

    private static void cancelled(LookBatch b) {
        Helpers.cancelled();
        unpin(b);
    }

    private static void unpin(LookBatch b) {
        int p = b.pin;
        b.pin = -1;
        BlockEpoch.unpin(p);
    }

    static void broken(Throwable t) {
        if (!broken) RustCore.LOG.error("[ruby] ordered: a slab batch failed, slabs are off for this run", t);
        broken = true;
    }

    String report() {
        String s = String.format(Locale.ROOT, "loops=%d batches=%d/%d items=%d busy=%d inline=%d hits=%d notReady=%d changed=%d",
            loops, published, gathered, items, busy, inline, hits, notReady, changed);
        loops = gathered = published = items = busy = notReady = inline = hits = changed = 0;
        return s;
    }
}
