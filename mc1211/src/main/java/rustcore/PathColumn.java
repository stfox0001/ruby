package rustcore;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.lang.invoke.VarHandle;
import java.lang.ref.PhantomReference;
import java.lang.ref.ReferenceQueue;
import java.util.HashSet;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import rustcore.ordered.BlockEpoch;
import rustcore.ordered.OrderedFlag;
import rustcore.ordered.ReadSet;
import sun.misc.Unsafe;

/**
 * Native copies of a chunk's sections for the path search. Made on first use, then kept up to date block by block.
 * Only the server thread writes to the native memory; another thread that changes a block only puts the copy on a list.
 *
 * <p>With -Druby.ordered=on or audit every thread may change, fill and read copies:
 * versions are unique per thread ({@code slot << 48 | n}), every change and free raises {@link BlockEpoch}, a change on any thread
 * is applied at once (a fill that a change overlapped leaves the copy outdated), creation and refresh of a column's copies take
 * the column's lock, and native memory is only freed when no pinned reader can still reach it. With the switch off every line
 * below runs as before.
 */
public final class PathColumn {
    /** What LevelChunk gets from the mixin. */
    public interface OfChunk {
        PathColumn rustcore$column();

        void rustcore$column(PathColumn column);
    }

    /** What PalettedContainer gets from the mixin. */
    public interface OfContainer {
        Copy rustcore$copy();

        void rustcore$copy(Copy copy);
    }

    /** Same layout as Section in path.rs. */
    public static final class Copy {
        private static final int SIZE = 16 + 2 * 4096;
        /** Keeps the memory: it is freed only after nobody can reach the column. */
        private final PathColumn column;
        private final PalettedContainer<BlockState> blocks;
        private final long address;
        /** The original reads no block of a section that counts none, whatever is in it. Volatile: read by writers on any thread. */
        private volatile boolean empty;
        /** Ordered only: raised by every change notice, so a fill on another thread knows that it may have read an old block. */
        private volatile int changes;

        private Copy(PathColumn column, PalettedContainer<BlockState> blocks) {
            this.column = column;
            this.blocks = blocks;
            address = column.memory.allocate(SIZE);
            U.putLong(address, 0);
            U.putLong(address + 8, 0);
        }

        /** Writes the state before the version, so a search in between notices. */
        private void set(int index, int id) {
            if (PathTable.wide(id)) U.putIntVolatile(null, address + 12, 1);
            U.putShortVolatile(null, address + 16 + 2L * index, (short) id);
            U.putLongVolatile(null, address, nextVersion());
            if (OrderedFlag.ON) BlockEpoch.bump();
        }

        private int id(int index) {
            return U.getShort(address + 16 + 2L * index) & 0xFFFF;
        }

        private void outdated() {
            U.putIntVolatile(null, address + 8, 0);
            U.putLongVolatile(null, address, nextVersion());
            if (OrderedFlag.ON) BlockEpoch.bump();
        }

        /** Returns false when the table is full. Ordered: one fill of a copy at a time, and a change during it leaves it outdated. */
        private boolean fill(boolean empty) {
            if (!OrderedFlag.ON) return fill(empty, 0);
            synchronized (this) {
                outdated();
                int seen = changes;
                if (!fill(empty, 1)) return false;
                // The cell reads above stay before this check (the writer side fences in PalettedContainerMixin).
                VarHandle.fullFence();
                if (changes != seen) outdated();
                else BlockEpoch.bump();
                return true;
            }
        }

        private boolean fill(boolean empty, int ordered) {
            if (ordered == 0) outdated();
            this.empty = empty;
            BlockState last = null;
            int id = 0;
            boolean wide = false;
            for (int i = 0; i < 4096; i++) {
                BlockState state = empty ? Blocks.AIR.defaultBlockState() : blocks.get(i & 15, i >> 8, i >> 4 & 15);
                if (state != last) {
                    id = PathTable.id(state);
                    if (id < 0) return false;
                    last = state;
                    wide |= PathTable.wide(id);
                }
                U.putShort(address + 16 + 2L * i, (short) id);
            }
            U.putInt(address + 12, wide ? 1 : 0);
            U.putLongVolatile(null, address, nextVersion());
            U.putIntVolatile(null, address + 8, PathTable.generation);
            if (ordered == 0) filled++;
            else FILLED.increment();
            return true;
        }
    }

    private static final class Memory extends PhantomReference<PathColumn> {
        private final LongArrayList blocks = new LongArrayList();

        Memory(PathColumn column) {
            super(column, UNUSED);
        }

        long allocate(int bytes) {
            long address = U.allocateMemory(bytes);
            blocks.add(address);
            return address;
        }
    }

    private static final Unsafe U = SettledFluids.UNSAFE;
    private static final ReferenceQueue<PathColumn> UNUSED = new ReferenceQueue<>();
    private static final Set<Memory> ALIVE = new HashSet<>();
    private static final AtomicIntegerFieldUpdater<Copy> CHANGES = AtomicIntegerFieldUpdater.newUpdater(Copy.class, "changes");
    /** Reads the version of a copy (offset 0), for ReadSet.valid. */
    public static final ReadSet.Versions VERSIONS = PathColumn::version;
    private static final Queue<Copy> CHANGED_ELSEWHERE = new ConcurrentLinkedQueue<>();
    /** Never used twice, so a chunk that was loaded again cannot look like the old one. */
    private static long lastVersion;
    private static long filled, elsewhere;
    /** Ordered on: several region threads fill and take changes at once, so these count without lost updates. */
    private static final LongAdder FILLED = new LongAdder(), ELSEWHERE = new LongAdder();

    static long filled() {
        return filled + FILLED.sum();
    }

    static long elsewhere() {
        return elsewhere + ELSEWHERE.sum();
    }

    /** Ordered: per thread {@code slot << 48 | n}; slot 0 is shared by threads past slot 65535. Versions are only compared for equality. */
    private static final class Versions {
        static final AtomicInteger SLOTS = new AtomicInteger();
        static final AtomicLong SHARED = new AtomicLong();
        static final ThreadLocal<long[]> MINE = ThreadLocal.withInitial(() -> {
            int slot = SLOTS.incrementAndGet();
            return new long[] {slot > 0xFFFF ? -1 : (long) slot << 48, 0};
        });

        static long next() {
            long[] mine = MINE.get();
            if (mine[0] < 0) return SHARED.incrementAndGet();
            return mine[0] | ++mine[1];
        }
    }

    /** Never 0 and never used twice. */
    private static long nextVersion() {
        if (!OrderedFlag.ON) return ++lastVersion;
        return Versions.next();
    }

    /** The version of the copy at this native address (ordered read sets). The address must still be pinned (BlockEpoch). */
    public static long version(long copyAddress) {
        return U.getLongVolatile(null, copyAddress);
    }

    /** The state with this PathTable number, the same instance the chunk holds, or null when the number is unknown. */
    public static BlockState state(int id) {
        return PathTable.stateOrNull(id);
    }

    /** The current PathTable generation (ordered read sets). */
    public static long generation() {
        return PathTable.generation;
    }

    /**
     * Ordered gather on the owner thread: makes the copies of sections {@code from..to} (indices, clamped) of the chunk current and
     * returns the native address of the chunk's column list, or 0 when one cannot be made current (table full). Reads no entity
     * and draws no random number; a fill asks PathTable about new states (the block code it calls is pure, see PathTable).
     */
    public static long gather(LevelChunk chunk, int from, int to) {
        int sections = chunk.getSectionsCount();
        PathColumn column = of(chunk, sections);
        for (int i = Math.max(0, from), end = Math.min(sections - 1, to); i <= end; i++) if (!column.refresh(chunk, i)) return 0;
        return column.address;
    }

    final long address;
    private final Copy[] copies;
    private final Memory memory;

    private PathColumn(int sections) {
        memory = new Memory(this);
        if (OrderedFlag.ON) {
            synchronized (ALIVE) {
                ALIVE.add(memory);
            }
        } else {
            ALIVE.add(memory);
        }
        copies = new Copy[sections];
        address = memory.allocate(8 * sections);
        U.setMemory(address, 8L * sections, (byte) 0);
    }

    static PathColumn of(LevelChunk chunk, int sections) {
        PathColumn column = ((OfChunk) chunk).rustcore$column();
        if (column == null && OrderedFlag.ON) {
            synchronized (PathColumn.class) {
                column = ((OfChunk) chunk).rustcore$column();
                if (column == null) ((OfChunk) chunk).rustcore$column(column = new PathColumn(sections));
            }
            return column;
        }
        if (column == null) ((OfChunk) chunk).rustcore$column(column = new PathColumn(sections));
        return column;
    }

    /** Makes the copy current. Returns false when the table is full. */
    boolean refresh(LevelChunk chunk, int index) {
        if (OrderedFlag.ON) {
            synchronized (this) {
                return refreshNow(chunk, index);
            }
        }
        return refreshNow(chunk, index);
    }

    private boolean refreshNow(LevelChunk chunk, int index) {
        LevelChunkSection section = chunk.getSection(index);
        Copy copy = copies[index];
        PalettedContainer<BlockState> blocks = section.getStates();
        if (copy == null || copy.blocks != blocks) {
            copy = ((OfContainer) blocks).rustcore$copy();
            // Known to the container before the blocks are read, so a change on another thread is not missed.
            if (copy == null && OrderedFlag.ON) copy = ordered(blocks);
            if (copy == null) ((OfContainer) blocks).rustcore$copy(copy = new Copy(this, blocks));
            copies[index] = copy;
            U.putLongVolatile(null, address + 8L * index, copy.address);
        }
        boolean empty = section.hasOnlyAir();
        return U.getInt(copy.address + 8) == PathTable.generation && copy.empty == empty || copy.fill(empty);
    }

    /** Ordered: two columns of one chunk may not happen, but two threads may meet at one container. */
    private Copy ordered(PalettedContainer<BlockState> blocks) {
        synchronized (PathColumn.class) {
            Copy copy = ((OfContainer) blocks).rustcore$copy();
            if (copy == null) {
                ((OfContainer) blocks).rustcore$copy(copy = new Copy(this, blocks));
                // Attached before any cell is read: a writer that fenced and saw no copy has its cell visible to the fill.
                VarHandle.fullFence();
            }
            return copy;
        }
    }

    /** Whether the copy belongs to the section that the chunk has now, and still has this version. */
    boolean current(LevelChunk chunk, int index, long version) {
        if (OrderedFlag.ON) {
            synchronized (this) {
                return currentNow(chunk, index, version);
            }
        }
        return currentNow(chunk, index, version);
    }

    private boolean currentNow(LevelChunk chunk, int index, long version) {
        Copy copy = copies[index];
        if (copy == null) return false;
        LevelChunkSection section = chunk.getSection(index);
        if (copy.blocks == section.getStates()) {
            if (copy.empty != section.hasOnlyAir()) copy.outdated();
            return U.getLong(copy.address) == version;
        }
        copies[index] = null;
        U.putLongVolatile(null, address + 8L * index, 0);
        return false;
    }

    /** Whether the copy still says what the original would read. Only for tests. */
    boolean honest(LevelChunk chunk, int index) {
        LevelChunkSection section = chunk.getSection(index);
        for (int i = 0; i < 4096; i++) {
            BlockState state = section.hasOnlyAir() ? Blocks.AIR.defaultBlockState() : section.getBlockState(i & 15, i >> 8, i >> 4 & 15);
            if (copies[index].id(i) != PathTable.id(state)) return false;
        }
        return true;
    }

    /** Whether every way to change a block is noticed here. Another mod may have replaced the methods. */
    static boolean changesAreSeen() {
        BlockState air = Blocks.AIR.defaultBlockState(), stone = Blocks.STONE.defaultBlockState(), dirt = Blocks.DIRT.defaultBlockState();
        PalettedContainer<BlockState> blocks = new PalettedContainer<>(air, net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        if (!((Object) blocks instanceof OfContainer known)) return false;
        Copy copy = new Copy(new PathColumn(1), blocks);
        known.rustcore$copy(copy);
        // A write only uses numbers the table has, so these must be known before.
        if (PathTable.id(stone) < 0 || PathTable.id(dirt) < 0 || !copy.fill(false)) return false;
        blocks.set(1, 2, 3, stone);
        blocks.getAndSet(4, 5, 6, stone);
        blocks.getAndSetUnchecked(7, 8, 9, dirt);
        return copy.id(2 << 8 | 3 << 4 | 1) == PathTable.id(stone) && copy.id(5 << 8 | 6 << 4 | 4) == PathTable.id(stone)
            && copy.id(8 << 8 | 9 << 4 | 7) == PathTable.id(dirt) && copy.id(0) == PathTable.id(air);
    }

    /** Something of this section changed. */
    public static void changed(Copy copy) {
        if (OrderedFlag.ON) {
            CHANGES.incrementAndGet(copy);
            copy.outdated();
            return;
        }
        if (PathSearch.onServerThread()) copy.outdated();
        else CHANGED_ELSEWHERE.add(copy);
    }

    /** A block of this section changed. */
    public static void changed(Copy copy, int index, Object state) {
        if (OrderedFlag.ON) {
            // Before anything else, so that a fill running on another thread right now cannot keep what it read.
            CHANGES.incrementAndGet(copy);
            if (U.getIntVolatile(null, copy.address + 8) != PathTable.generation) return;
            // An air write may take the section's last block: LevelChunk then answers AIR for every cell, and the copy would still
            // hold cave_air or void_air. The block count is not known here (the section updates it after the write), so any air
            // write outdates the copy; the next gather fills it again with the section's emptiness.
            int id = copy.empty || ((BlockState) state).isAir() ? -1 : PathTable.known((BlockState) state);
            if (id < 0) copy.outdated();
            else copy.set(index, id);
            return;
        }
        if (!PathSearch.onServerThread()) {
            CHANGED_ELSEWHERE.add(copy);
            return;
        }
        if (U.getInt(copy.address + 8) != PathTable.generation) return;
        // Inside the write no block code may run: a new state waits for the next refresh, which asks it outside any write.
        int id = copy.empty ? -1 : PathTable.known((BlockState) state);
        if (id < 0) copy.outdated();
        else copy.set(index, id);
    }

    static void takeOthersChanges() {
        if (!OrderedFlag.ON) {
            for (Copy copy; (copy = CHANGED_ELSEWHERE.poll()) != null; elsewhere++) copy.outdated();
            return;
        }
        int taken = 0;
        for (Copy copy; (copy = CHANGED_ELSEWHERE.poll()) != null; taken++) copy.outdated();
        if (taken != 0) ELSEWHERE.add(taken);
    }

    /** Frees what belonged to unloaded chunks. No search may run. */
    static void freeUnused() {
        // The list holds its copies, and with them their columns.
        takeOthersChanges();
        if (OrderedFlag.ON) {
            // A slab's read set or a batch in flight may still hold these addresses: they wait for the pins older than this.
            for (Memory memory; (memory = (Memory) UNUSED.poll()) != null; ) {
                synchronized (ALIVE) {
                    ALIVE.remove(memory);
                }
                memory.blocks.forEach(BlockEpoch::defer);
            }
            BlockEpoch.release(U::freeMemory);
            return;
        }
        for (Memory memory; (memory = (Memory) UNUSED.poll()) != null; ) {
            ALIVE.remove(memory);
            memory.blocks.forEach(U::freeMemory);
        }
    }

    static int alive() {
        if (OrderedFlag.ON) {
            synchronized (ALIVE) {
                return ALIVE.size();
            }
        }
        return ALIVE.size();
    }
}
