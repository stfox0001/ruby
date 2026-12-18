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

/** Native copies of a chunk's sections for pathfinding, updated block-by-block.
 * Without ordered mode only the server thread writes native memory; with ordered mode any thread may update/fill, using per-thread versions, locks, and BlockEpoch-deferred frees. */
public final class PathColumn {
    public interface OfChunk {
        PathColumn rustcore$column();

        void rustcore$column(PathColumn column);
    }

    public interface OfContainer {
        Copy rustcore$copy();

        void rustcore$copy(Copy copy);
    }

    /** Same native memory layout as Section in path.rs. */
    public static final class Copy {
        private static final int SIZE = 16 + 2 * 4096;
        private final PathColumn column;
        private final PalettedContainer<BlockState> blocks;
        private final long address;
        private volatile boolean empty;
        private volatile int changes;

        private Copy(PathColumn column, PalettedContainer<BlockState> blocks) {
            this.column = column;
            this.blocks = blocks;
            address = column.memory.allocate(SIZE);
            U.putLong(address, 0);
            U.putLong(address + 8, 0);
        }

        /** Writes state before version so concurrent searches notice changes. */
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

        /** Returns false if PathTable is full; ordered mode serializes fills and invalidates on concurrent writes. */
        private boolean fill(boolean empty) {
            if (!OrderedFlag.ON) return fill(empty, 0);
            synchronized (this) {
                outdated();
                int seen = changes;
                if (!fill(empty, 1)) return false;
                // Keep cell reads before checking changes (paired with writer fence in PalettedContainerMixin).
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
    public static final ReadSet.Versions VERSIONS = PathColumn::version;
    private static final Queue<Copy> CHANGED_ELSEWHERE = new ConcurrentLinkedQueue<>();
    private static long lastVersion;
    private static long filled, elsewhere;
    private static final LongAdder FILLED = new LongAdder(), ELSEWHERE = new LongAdder();

    static long filled() {
        return filled + FILLED.sum();
    }

    static long elsewhere() {
        return elsewhere + ELSEWHERE.sum();
    }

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

    /** Unique, non-zero version per copy update. */
    private static long nextVersion() {
        if (!OrderedFlag.ON) return ++lastVersion;
        return Versions.next();
    }

    /** Reads the copy version; caller must hold a BlockEpoch pin. */
    public static long version(long copyAddress) {
        return U.getLongVolatile(null, copyAddress);
    }

    public static BlockState state(int id) {
        return PathTable.stateOrNull(id);
    }

    public static long generation() {
        return PathTable.generation;
    }

    /** Refreshes sections from..to and returns the native column address, or 0 if PathTable is full. */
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
            if (copy == null && OrderedFlag.ON) copy = ordered(blocks);
            if (copy == null) ((OfContainer) blocks).rustcore$copy(copy = new Copy(this, blocks));
            copies[index] = copy;
            U.putLongVolatile(null, address + 8L * index, copy.address);
        }
        boolean empty = section.hasOnlyAir();
        return U.getInt(copy.address + 8) == PathTable.generation && copy.empty == empty || copy.fill(empty);
    }

    private Copy ordered(PalettedContainer<BlockState> blocks) {
        synchronized (PathColumn.class) {
            Copy copy = ((OfContainer) blocks).rustcore$copy();
            if (copy == null) {
                ((OfContainer) blocks).rustcore$copy(copy = new Copy(this, blocks));
                // Fence before any fill reads so concurrent writers that missed the copy have visible writes.
                VarHandle.fullFence();
            }
            return copy;
        }
    }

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

    boolean honest(LevelChunk chunk, int index) {
        LevelChunkSection section = chunk.getSection(index);
        for (int i = 0; i < 4096; i++) {
            BlockState state = section.hasOnlyAir() ? Blocks.AIR.defaultBlockState() : section.getBlockState(i & 15, i >> 8, i >> 4 & 15);
            if (copies[index].id(i) != PathTable.id(state)) return false;
        }
        return true;
    }

    /** Self-check that PalettedContainer write hooks still reach PathColumn. */
    static boolean changesAreSeen() {
        BlockState air = Blocks.AIR.defaultBlockState(), stone = Blocks.STONE.defaultBlockState(), dirt = Blocks.DIRT.defaultBlockState();
        PalettedContainer<BlockState> blocks = new PalettedContainer<>(air, net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        if (!((Object) blocks instanceof OfContainer known)) return false;
        Copy copy = new Copy(new PathColumn(1), blocks);
        known.rustcore$copy(copy);
        if (PathTable.id(stone) < 0 || PathTable.id(dirt) < 0 || !copy.fill(false)) return false;
        blocks.set(1, 2, 3, stone);
        blocks.getAndSet(4, 5, 6, stone);
        blocks.getAndSetUnchecked(7, 8, 9, dirt);
        return copy.id(2 << 8 | 3 << 4 | 1) == PathTable.id(stone) && copy.id(5 << 8 | 6 << 4 | 4) == PathTable.id(stone)
            && copy.id(8 << 8 | 9 << 4 | 7) == PathTable.id(dirt) && copy.id(0) == PathTable.id(air);
    }

    public static void changed(Copy copy) {
        if (OrderedFlag.ON) {
            CHANGES.incrementAndGet(copy);
            copy.outdated();
            return;
        }
        if (PathSearch.onServerThread()) copy.outdated();
        else CHANGED_ELSEWHERE.add(copy);
    }

    public static void changed(Copy copy, int index, Object state) {
        if (OrderedFlag.ON) {
            // Increment before checking generation so an overlapping fill on another thread cannot publish stale data.
            CHANGES.incrementAndGet(copy);
            if (U.getIntVolatile(null, copy.address + 8) != PathTable.generation) return;
            // Air writes may empty the section (vanilla returns AIR for empty sections), so outdate to recheck emptiness.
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
        // Avoid running block code during a write; unknown states wait for the next refresh.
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

    /** Frees native memory for unloaded chunks; in ordered mode defers frees via BlockEpoch until pins clear. */
    static void freeUnused() {
        takeOthersChanges();
        if (OrderedFlag.ON) {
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
