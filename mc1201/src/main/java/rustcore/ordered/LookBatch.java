package rustcore.ordered;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import rustcore.NativeLib;
import rustcore.PathRequest;
import sun.misc.Unsafe;

/**
 * Up to 32 items for one NativeLib.look call. add* run on the owner thread and read only that thread's entities
 * and the native column pointers; run() runs on any thread and touches no game object. Frozen interface. Owner: part B.
 *
 * <p>Contract with the slab's use side (part A): {@link Slab#prepare} clears the read set, so its generation is 0, which no PathTable
 * generation ever is. run() sets the generation (the one seen at gather time) and the read pairs only for a slab that Rust filled
 * completely; a slab that was not filled, was MISSING or TOO_BIG keeps generation 0 and so is never valid. The owner may read a slab
 * only after the batch's claim is DONE (the claim's volatile write orders everything run() wrote before it).
 */
public final class LookBatch {
    public static final int MAX_ITEMS = 32;
    static final int MAGIC = 0x4C4F4F4B, VERSION = 1, KIND_SLAB = 1, KIND_PATH = 2;
    static final int HEADER = 32, ITEM_HEAD = 16, SLAB_ITEM = ITEM_HEAD + 72, PATH_ITEM = ITEM_HEAD + 48;
    static final int OK = 0, MISSING = 1, TOO_BIG = 2, JAVA = 3, NOT_RUN = -1;
    /** Count, reserved, 16 pairs. */
    private static final int SLAB_READS = 8 + 16 * ReadSet.MAX;
    private static final int MEMORY = HEADER + MAX_ITEMS * SLAB_ITEM;
    /** The native memory one batch makes (header and items, read sets, column lists). */
    static final long NATIVE_BYTES = MEMORY + (long) SLAB_READS * MAX_ITEMS + 32L * MAX_ITEMS;
    /** Room at the world border and the build limits, in blocks: a slab never reaches past them. */
    private static final double BORDER_ROOM = 16;
    private static final Unsafe U = PathRequest.unsafe();

    final Claim claim = new Claim();
    long epoch;
    /**
     * The BlockEpoch pin of this batch, or -1: taken by the owner before the gather takes native addresses, released by whoever runs
     * the batch (before done()) or by the owner when the batch is cancelled or never published. So a helper that still runs it after
     * the loop ended keeps the copies it reads alive, and the owner never waits for it.
     */
    int pin = -1;
    /** Rises with every reset, so a PathSpec can tell that its batch was used again (and so had ended). */
    int round;

    /** Native header and items, then the read set outputs of the slab items; made on first use. */
    private long memory, reads;
    /** Where begin() records its blocks, so that the window's Cleaner can free them; null for a batch outside a window. */
    Window.Natives natives;
    private int size, used;
    private final Slab[] slabs = new Slab[MAX_ITEMS];
    private final PathSpec[] specs = new PathSpec[MAX_ITEMS];
    private final int[] offsets = new int[MAX_ITEMS];
    /** The chunks whose native copies the items point to: they stay reachable, so their memory is not freed before run() ends. */
    private final Object[] keep = new Object[MAX_ITEMS * 4];
    private int kept;
    /** The state table and its generation at gather time (owner thread). */
    private long states;
    private int statesLength, generation;
    /** What the last run returned (0, or a negative batch status). */
    private int result = NOT_RUN;

    // Counters of this batch's adds and fills, summed by the report of whoever owns the batch.
    long slabsAdded, slabsRefused, slabsFilled, slabsMissing;

    /** Gathers a slab item for {@code e} into {@code slab}; false when not allowed or too big (plan 5.2). */
    public boolean addSlab(Entity e, Slab slab) {
        if (size == MAX_ITEMS || !OrderedFlag.kind(Kind.SLAB) || !PathRequest.ready()) return false;
        if (!allowed(e)) return refuse();
        AABB box = e.getBoundingBox();
        Vec3 d = e.getDeltaMovement();
        int[] x = edge(box.minX, box.maxX, d.x), z = edge(box.minZ, box.maxZ, d.z);
        if (x == null || z == null) return refuse();
        int y0 = Mth.floor(box.minY - 1), y1 = Mth.floor(box.maxY + 1);
        ServerLevel level = (ServerLevel) e.level();
        if (y1 - y0 + 1 > Slab.MAX_EDGE || y0 < level.getMinBuildHeight() || y1 >= level.getMaxBuildHeight()) return refuse();
        if (!slab.prepare(x[0], y0, z[0], x[1] - x[0] + 1, y1 - y0 + 1, z[1] - z[0] + 1)) return refuse();
        long out = slab.states();
        if (out == 0) return refuse();
        int cx0 = x[0] >> 4, cz0 = z[0] >> 4, width = (x[1] >> 4) - cx0 + 1, depth = (z[1] >> 4) - cz0 + 1;
        int sections = level.getSectionsCount(), min = level.getMinBuildHeight();
        int low = (y0 - min) >> 4, high = (y1 - min) >> 4;
        if (size == 0) begin();
        if (kept + width * depth > keep.length) return refuse();
        long item = memory + used;
        // The column list of item i sits after all read set outputs.
        long columns = reads + (long) SLAB_READS * MAX_ITEMS + 32L * size;
        for (int i = 0; i < width; i++) {
            for (int j = 0; j < depth; j++) {
                LevelChunk chunk = chunkNow(level, cx0 + i, cz0 + j);
                if (chunk == null || chunk.getClass() != LevelChunk.class) return refuse();
                long column = PathRequest.column(chunk, sections, low, high);
                if (column == 0) return refuse();
                for (int sec = Math.max(0, low), top = Math.min(sections - 1, high); sec <= top; sec++) if (!slab.section(chunk, sec)) return refuse();
                keep[kept++] = chunk;
                U.putLong(columns + 8L * (i * depth + j), column);
            }
        }
        long body = item + ITEM_HEAD;
        U.putInt(item, KIND_SLAB);
        U.putInt(item + 4, NOT_RUN);
        U.putInt(item + 8, SLAB_ITEM);
        U.putInt(item + 12, 0);
        U.putInt(body, x[0]);
        U.putInt(body + 4, y0);
        U.putInt(body + 8, z[0]);
        U.putByte(body + 12, (byte) slab.sx);
        U.putByte(body + 13, (byte) slab.sy);
        U.putByte(body + 14, (byte) slab.sz);
        U.putByte(body + 15, (byte) 0);
        U.putInt(body + 16, cx0);
        U.putInt(body + 20, cz0);
        U.putInt(body + 24, width);
        U.putInt(body + 28, depth);
        U.putInt(body + 32, min);
        U.putInt(body + 36, sections);
        U.putLong(body + 40, columns);
        U.putLong(body + 48, out);
        U.putLong(body + 56, reads + (long) SLAB_READS * size);
        U.putInt(body + 64, generation);
        U.putInt(body + 68, 0);
        slabs[size] = slab;
        offsets[size++] = used;
        used += SLAB_ITEM;
        slabsAdded++;
        return true;
    }

    /**
     * The FULL chunk if it is loaded, else null; never loads, any thread, no profiler count and no cache change (unlike getChunkNow).
     * Same reads as free.Threads.chunkNow, whose accessor exists only with regions free.
     */
    static LevelChunk chunkNow(ServerLevel level, int x, int z) {
        net.minecraft.server.level.ChunkHolder h = ((rustcore.mixin.ordered.SlabChunkMapAccess) level.getChunkSource().chunkMap).rustcore$slabVisible(net.minecraft.world.level.ChunkPos.asLong(x, z));
        if (h == null) return null;
        com.mojang.datafixers.util.Either<net.minecraft.world.level.chunk.ChunkAccess, net.minecraft.server.level.ChunkHolder.ChunkLoadingFailure> e = h.getFutureIfPresent(net.minecraft.world.level.chunk.ChunkStatus.FULL).getNow(null);
        if (e == null) return null;
        return e.left().orElse(null) instanceof LevelChunk c ? c : null;
    }

    private boolean refuse() {
        slabsRefused++;
        return false;
    }

    /** The entities whose blocks a slab may stand for (plan 5.2). */
    private static boolean allowed(Entity e) {
        if (e instanceof ServerPlayer || e.isSpectator() || e.noPhysics || !(e.level() instanceof ServerLevel level)) return false;
        if (e.getBoundingBox().getClass() != AABB.class) return false;
        WorldBorder border = level.getWorldBorder();
        return border.getDistanceToBorder(e) > BORDER_ROOM + Math.max(e.getBbWidth(), 1);
    }

    /**
     * The cells along one axis: the box padded by max(1, 2|d|), at most MAX_EDGE cells. When that is too wide, the padding behind the
     * movement shrinks to 1 and the one ahead to what fits; null when even 1 on both sides does not fit.
     */
    static int[] edge(double min, double max, double d) {
        double pad = Math.max(1, 2 * Math.abs(d));
        int lo = Mth.floor(min - pad), hi = Mth.floor(max + pad);
        if (hi - lo + 1 <= Slab.MAX_EDGE) return new int[] {lo, hi};
        lo = Mth.floor(min - 1);
        hi = Mth.floor(max + 1);
        if (hi - lo + 1 > Slab.MAX_EDGE) return null;
        if (d > 0) hi = Math.min(Mth.floor(max + pad), lo + Slab.MAX_EDGE - 1);
        else lo = Math.max(Mth.floor(min - pad), hi - Slab.MAX_EDGE + 1);
        return new int[] {lo, hi};
    }

    /** Gathers a predicted path request; false when there is nothing to predict. Called by {@link PathSpec#predict}. */
    public boolean addPath(Mob mob, PathSpec spec) {
        if (size == MAX_ITEMS || spec == null || !spec.ready) return false;
        if (size == 0) begin();
        long item = memory + used, body = item + ITEM_HEAD;
        U.putInt(item, KIND_PATH);
        U.putInt(item + 4, NOT_RUN);
        U.putInt(item + 8, PATH_ITEM);
        U.putInt(item + 12, 0);
        U.putLong(body, spec.request);
        U.putLong(body + 8, spec.columns);
        U.putInt(body + 16, spec.columnsLength);
        U.putInt(body + 20, 0);
        U.putLong(body + 24, spec.out);
        U.putLong(body + 32, spec.reads);
        U.putInt(body + 40, 0);
        U.putInt(body + 44, 0);
        specs[size] = spec;
        offsets[size++] = used;
        used += PATH_ITEM;
        spec.batch = this;
        spec.round = round;
        spec.item = item;
        return true;
    }

    /** The first item: memory, the table and the epoch this batch is gathered in. */
    private void begin() {
        if (memory == 0) {
            memory = U.allocateMemory(MEMORY);
            // Read sets, then the column lists of the slabs (at most 2 x 2 columns, 32 bytes each).
            reads = U.allocateMemory((long) SLAB_READS * MAX_ITEMS + 32L * MAX_ITEMS);
            if (natives != null) {
                natives.add(memory);
                natives.add(reads);
            }
        }
        epoch = BlockEpoch.now();
        states = PathRequest.states();
        statesLength = PathRequest.statesLength();
        generation = PathRequest.generation();
        used = HEADER;
    }

    /** One JNI call for all items; sets the read sets. Any thread; touches no game object. */
    public void run() {
        if (size == 0) return;
        U.putInt(memory, MAGIC);
        U.putInt(memory + 4, VERSION);
        U.putInt(memory + 8, size);
        U.putInt(memory + 12, 0);
        U.putLong(memory + 16, memory + HEADER);
        U.putLong(memory + 24, 0);
        result = NativeLib.look(memory, states, statesLength);
        for (int i = 0; i < size; i++) {
            Slab slab = slabs[i];
            if (slab == null) continue;
            long item = memory + offsets[i];
            ReadSet set = slab.reads();
            set.clear();
            if (result != 0 || U.getInt(item + 4) != OK) {
                slabsMissing++;
                continue;
            }
            long at = reads + (long) SLAB_READS * i;
            int count = U.getInt(at);
            boolean all = count > 0;
            for (int k = 0; k < count && all; k++) all = set.add(U.getLong(at + 8 + 16L * k), U.getLong(at + 16 + 16L * k));
            if (!all) {
                set.clear();
                slabsMissing++;
                continue;
            }
            set.generation(generation);
            // Part A: valid() also needs the fill marked done; before the claim goes DONE (Helpers.run calls done() after run()).
            slab.filled();
            slabsFilled++;
        }
    }

    public int size() {
        return size;
    }

    /**
     * After run() (by whoever ran it, before done()) or for a batch nobody will run: the native copies are not read any more, so
     * the chunks that kept them reachable can go. A finished batch then keeps no level alive while it waits in its ring slot.
     */
    void dropKeep() {
        for (int i = 0; i < kept; i++) keep[i] = null;
        kept = 0;
    }

    public void reset() {
        claim.reset();
        for (int i = 0; i < size; i++) {
            slabs[i] = null;
            specs[i] = null;
        }
        for (int i = 0; i < kept; i++) keep[i] = null;
        size = kept = 0;
        used = HEADER;
        result = NOT_RUN;
        round++;
    }

    public Claim claim() {
        return claim;
    }

    /** The BlockEpoch value when the batch was gathered: native frees of older copies wait until it is done. */
    public long epoch() {
        return epoch;
    }

    /** The status Rust gave an item, NOT_RUN before run(). */
    int status(long item) {
        return result != 0 ? NOT_RUN : U.getInt(item + 4);
    }

    /** Frees the native memory. Only when no run() of this batch can happen any more, and never for a batch of a window (its Cleaner frees). */
    public void free() {
        reset();
        if (memory != 0) {
            U.freeMemory(memory);
            U.freeMemory(reads);
            memory = reads = 0;
        }
    }
}
