package rustcore.ordered;

import java.lang.ref.Cleaner;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.world.entity.Entity;
import rustcore.RustCore;

/**
 * The look-ahead window of one loop owner (plan 5.2). Owner thread only, except the batches, which helpers take through their Claim.
 *
 * <p>At loop start the walk is copied (the snapshot). Before entity <i>i</i> ticks, every batch that covers entities up to
 * <i>i + {@link #AHEAD}</i> is gathered and published; batch <i>k</i> covers snapshot entries <i>32k .. 32k+31</i> and lives in ring
 * slot <i>k mod {@link #RING}</i>. Those entities have not ticked yet in this loop. When entity <i>i</i> ticks, its slab is used
 * only when its batch is DONE and the slab is still valid; a NEW batch is claimed and filled inline by the owner when the pay model
 * allows the kind, a RUNNING one means the original runs. The owner never waits for a helper, not even in {@link #end}: each batch
 * holds a BlockEpoch pin of its own from before its gather until it is run or cancelled, so a helper that still runs it after the
 * loop ended (a below-normal pool thread the system put aside) keeps what it reads alive. Its ring slot stays busy until it is done,
 * and the next loop skips it; its slabs are never read after end().
 *
 * <p>An entity that is not where the snapshot expects it (new in this loop, skipped, or walked in another order) gets no slab.
 */
final class Window {
    static final int AHEAD = 64, BATCH = LookBatch.MAX_ITEMS, RING = 4;
    /** Look-ahead to search for the next entity of the walk, when entities were skipped. */
    private static final int SEEK = 16;
    /** What one window may hold: slabs (1 KB states, 256 B read set) and the native memory of RING batches, plus the snapshot. */
    static final long BYTES = (long) RING * BATCH * (1024 + 256) + RING * LookBatch.NATIVE_BYTES + 16 * 1024;
    private static final Cleaner CLEANER = Cleaner.create();
    /** A helper's batch threw: slabs are off for the rest of the run (they cannot differ by construction, so this is a bug). */
    static volatile boolean broken;
    /** The memory cap was reached once (logged once per run). */
    private static volatile boolean capWarned;
    /** Frees the natives and gives the budget back, once: at {@link #retire} or, failing that, when the Owner is collected. */
    private Cleaner.Cleanable cleanable;
    /** The owner is gone (Ordered.retire): no memory is taken again. */
    private boolean retired;

    final Ordered.Owner owner;
    /** Empty until the first loop with a window (made with the budget in {@link #ready}). */
    LookBatch[] batches = new LookBatch[0];
    /** The batch number each ring slot holds in this loop, or -1. */
    private final int[] batchNo = new int[RING];
    private Slab[] slabs;
    private final boolean[] added = new boolean[RING * BATCH];
    private Entity[] walk = new Entity[256];
    private int size, cursor, current, nextBatch, counted, checked;
    /** The BlockEpoch pin held from loop start to end(): slabs check their read sets at copy addresses. -1 = none. */
    private int pin = -1;

    // Statistics, until the next report.
    private long loops, gathered, published, items, busy, notReady, inline, hits, changed;

    private Window(Ordered.Owner owner) {
        this.owner = owner;
        Arrays.fill(batchNo, -1);
    }

    /**
     * The native blocks of one window (slab states, batch memory). Held by the Cleaner action, which must not reach the Window or
     * the Owner; the slabs and batches add what they allocate.
     */
    static final class Natives {
        private long[] addresses = new long[RING * BATCH + 2 * RING];
        private int count;

        synchronized void add(long address) {
            if (count == addresses.length) addresses = Arrays.copyOf(addresses, count * 2);
            addresses[count++] = address;
        }

        /**
         * The owner is gone. A helper may still run one of its batches (it holds the batch, not the owner), so the blocks go to
         * BlockEpoch.defer: that batch's pin is older, and they are freed only after it was released.
         */
        synchronized void free() {
            for (int i = 0; i < count; i++) BlockEpoch.defer(addresses[i]);
            count = 0;
        }
    }

    /** A window for this owner (no memory yet: that is taken at the first loop with enough entities), or null after a failure. */
    static Window make(Ordered.Owner o) {
        return broken ? null : new Window(o);
    }

    /** Takes the budget and makes the slabs and batches, once; false while the memory cap is reached (tried again next loop). */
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

    /** Loop start: false when there is no window this loop (too few entities). */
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
        // The snapshot is work for the slabs (publish counts its own time).
        owner.pay.spent(Kind.SLAB, System.nanoTime() - t0);
        try {
            Helpers.register(this);
            int want = Math.min(size - 1, AHEAD) / BATCH;
            while (nextBatch <= want) publish(nextBatch++);
        } catch (RuntimeException | Error t) {
            // No active window then, so loopEnd would not call end(): release the pin and the batches here.
            end();
            throw t;
        }
        return true;
    }

    /** Before an entity ticks: finds it in the snapshot and publishes the batches up to AHEAD entities after it. */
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
            // A helper still runs the batch of four slots ago: these entities get no slab (the owner never waits in the loop).
            busy++;
            return;
        }
        batchNo[slot] = -1;
        PayModel pay = owner.pay;
        if (!pay.kindOn(Kind.SLAB)) return;
        long t0 = System.nanoTime();
        // Before the gather takes any native address (see BlockEpoch): the batch may outlive this loop.
        int batchPin = BlockEpoch.pin();
        if (batchPin < 0) return;
        b.reset();
        // A pin left by a gather that threw (its loop did not end normally).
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

    /** The slab of the entity that ticks now, or null. */
    Slab slab(Entity e) {
        int i = current;
        if (i < 0 || walk[i] != e) return null;
        int k = i / BATCH, slot = k % RING, at = slot * BATCH + i % BATCH;
        if (batchNo[slot] != k || !added[at] || broken) return null;
        PayModel pay = owner.pay;
        LookBatch b = batches[slot];
        Claim c = b.claim();
        if (c.state() == Claim.NEW && pay.kindOn(Kind.SLAB) && c.claim()) {
            // Nobody took it yet: the owner fills the whole batch now (its other entities come next).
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
        // A replaced section container moves no version: checked once per entity tick (the entity's own tick replaces none).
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
        // Hits go to the pay model per answered read (Slab.answered), with sampled times; here only the count for the report.
        if (first) hits++;
        return s;
    }

    /**
     * Loop end: cancels what nobody took. A batch that a helper runs now is not waited for: it holds its own pin, releases it when
     * it is done, and its slot stays busy until then.
     */
    void end() {
        long t0 = System.nanoTime();
        for (LookBatch b : batches) {
            Claim c = b.claim();
            if (c.cancel()) cancelled(b);
            // Gathered but not published (a gather that threw): nobody else will release its pin.
            else if (c.state() == Claim.GATHERING) unpin(b);
            // A batch a helper still runs drops its chunks itself when done (Helpers.run).
            if (c.idle()) b.dropKeep();
        }
        // Slabs are never read after end(), and only the owner touches their chunks: none may keep a level alive (Ordered.OWNERS).
        if (slabs != null) for (Slab s : slabs) s.forget();
        Helpers.unregister(this);
        owner.pay.spent(Kind.SLAB, System.nanoTime() - t0);
        if (pin >= 0) BlockEpoch.unpin(pin);
        pin = -1;
        Arrays.fill(walk, 0, size, null);
        size = 0;
        cursor = current = counted = checked = -1;
    }

    /**
     * The owner retired (a merged or ended free region): frees the natives through BlockEpoch.defer and gives the budget back now,
     * instead of when the GC collects the Owner. Owner not in a loop (Ordered.retire waits for loopEnd); a helper that still runs one
     * of its batches holds an older pin, so what it touches is freed only after that.
     */
    void retire() {
        retired = true;
        if (cleanable != null) cleanable.clean();
        cleanable = null;
        slabs = null;
        batches = new LookBatch[0];
    }

    /** The owner cancelled a published batch: nobody runs it, so its pin is the owner's to release. */
    private static void cancelled(LookBatch b) {
        Helpers.cancelled();
        unpin(b);
    }

    /** Owner only, for a batch that nobody can claim (cancelled or never published). */
    private static void unpin(LookBatch b) {
        int p = b.pin;
        b.pin = -1;
        BlockEpoch.unpin(p);
    }

    static void broken(Throwable t) {
        if (!broken) RustCore.LOG.error("[ruby] ordered: a slab batch failed, slabs are off for this run", t);
        broken = true;
    }

    /** For the flip line; resets the counts. */
    String report() {
        String s = String.format(Locale.ROOT, "loops=%d batches=%d/%d items=%d busy=%d inline=%d hits=%d notReady=%d changed=%d",
            loops, published, gathered, items, busy, inline, hits, notReady, changed);
        loops = gathered = published = items = busy = notReady = inline = hits = changed = 0;
        return s;
    }
}
