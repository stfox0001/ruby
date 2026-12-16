package rustcore;

import java.lang.ref.Cleaner;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import rustcore.region.RegionThread;
import sun.misc.Unsafe;

/**
 * The bounding boxes of one crowded entity section, side by side in memory, in the order of the section. For the server thread, or the
 * region which owns the section. With ordered stage 0 (Crowd.FREE) also for the free region thread whose region owns the section's
 * land right now ({@link #regionOwns}); each such thread writes its rows into its own {@link Rows}.
 */
public final class BoxTable {
    private static final Unsafe UNSAFE = SettledFluids.UNSAFE;
    private static final Cleaner CLEANER = Cleaner.create();
    private static final Entity[] NONE = {};
    private static final Rows SERVER = new Rows();
    /** Stage 0: the rows of each free region thread. Their memory is freed by the cleaner when the thread is gone. */
    private static final ThreadLocal<Rows> FREE_ROWS = ThreadLocal.withInitial(Rows::cleaned);

    /** Where the searches of one thread write their rows. Copied out before anything else runs. */
    public static final class Rows {
        private long address;
        private int size;
        /** Stage 0: the same address, for the cleaner, which must not hold the Rows object itself. */
        private long[] cleaned;

        /** Stage 0: rows whose memory is freed when they are no longer reachable (the free region thread ended). */
        static Rows cleaned() {
            Rows rows = new Rows();
            long[] address = rows.cleaned = new long[1];
            CLEANER.register(rows, () -> {
                if (address[0] != 0) UNSAFE.freeMemory(address[0]);
            });
            return rows;
        }

        private long atLeast(int rows, int capacity) {
            if (size < rows) {
                free();
                size = capacity;
                address = UNSAFE.allocateMemory(size * 4L);
                if (cleaned != null) cleaned[0] = address;
            }
            return address;
        }

        public void free() {
            if (address != 0) UNSAFE.freeMemory(address);
            address = 0;
            size = 0;
            if (cleaned != null) cleaned[0] = 0;
        }
    }

    /** Kept apart from the table, or the cleaner would keep the table alive. */
    private static final class Memory implements Runnable {
        final long address;

        Memory(int rows) {
            address = UNSAFE.allocateMemory(rows * 48L);
        }

        @Override
        public void run() {
            UNSAFE.freeMemory(address);
        }
    }

    private Entity[] entities;
    private Cleaner.Cleanable cleanable;
    private long address;
    private int capacity;
    private int rows;
    private int alive;
    private final Thread owner = Crowd.owner();
    /** Stage 0: the level's regions and the land key (FreeLevel.sectionOfBlock) of the section, or null when the level has none. */
    private final rustcore.free.FreeLevel free;
    private final long land;
    volatile boolean stale;
    /** Counts every change: a search walking this table knows when a callback changed the section. */
    int mods;
    /** Shared by the searches that started since the last change of the lists of the section; see before(). */
    private Before before;

    /** Per row: the entity a remove took out, and the change count then. Kept until the next resize, so a holder can still see the row. */
    private Entity[] gone;
    private int[] goneAt;

    /**
     * The entities of the section in order, as they were when the searches holding this started. Set at the first change
     * after that, without a copy: the rows as they were then are the first {@code rows} rows of {@code entities} (an add only
     * appends, a resize puts in a new array), plus those emptied by a remove since that change.
     */
    static final class Before {
        private Entity[] entities;
        private Entity[] gone;
        private int[] goneAt;
        private int rows;
        private int mods;

        /** False while no list of the section was changed through the table since the searches holding this started. */
        boolean set() {
            return entities != null;
        }

        /** Only for a walk a callback changed. */
        Entity[] entities() {
            List<Entity> was = new ArrayList<>(rows);
            for (int i = 0; i < rows; i++) {
                if (entities[i] != null) was.add(entities[i]);
                else if (goneAt[i] - mods >= 0) was.add(gone[i]);
            }
            return was.toArray(new Entity[0]);
        }
    }

    /** For a search that starts now. Copying only when a list really changes keeps the searches cheap. */
    Before before() {
        if (before == null) before = new Before();
        return before;
    }

    /** Called before the rows change: the rows still are the section the waiting searches started on. */
    private void changing() {
        if (before == null) return;
        before.entities = entities;
        before.gone = gone;
        before.goneAt = goneAt;
        before.rows = rows;
        before.mods = mods;
        before = null;
    }

    BoxTable(int size) {
        this(size, null, 0);
    }

    private BoxTable(int size, rustcore.free.FreeLevel free, long land) {
        this.free = free;
        this.land = land;
        resize(Math.max(32, size * 2));
    }

    /**
     * Stage 0: a table that knows the land of its section, so that free region threads can tell whether it is theirs. All entities
     * of one section stand in one land (a land is 4x4 chunks, a section one chunk wide); null if they do not (then no table).
     */
    static BoxTable inLand(java.util.Collection<?> all) {
        rustcore.free.FreeLevel fl = null;
        long land = 0;
        boolean first = true;
        for (Object o : all) {
            if (!(o instanceof Entity e)) return null;
            long l = rustcore.free.FreeLevel.sectionOfBlock(e.getBlockX(), e.getBlockZ());
            if (first) {
                fl = rustcore.free.FreeLevel.of(e.level());
                land = l;
                first = false;
            } else if (l != land) {
                return null;
            }
        }
        return new BoxTable(all.size(), fl, fl == null ? 0 : land);
    }

    /** Stage 0: true on the free region thread whose region owns this table's land now. Land changes only while every region is parked. */
    boolean regionOwns() {
        return free != null && Thread.currentThread() instanceof rustcore.free.RegionThread && free.zoneOfSection(land) == rustcore.free.RegionData.current();
    }

    int size() {
        return alive;
    }

    /** Returns false when the entity already is in a table, so the one-row-per-entity rule cannot hold. */
    boolean add(Entity entity) {
        Boxed boxed = (Boxed) entity;
        if (boxed.rustcore$table() != null) return false;
        changing();
        if (rows == capacity) resize(Math.max(32, alive * 2));
        entities[rows] = entity;
        boxed.rustcore$place(this, rows);
        write(rows++, entity.getBoundingBox());
        alive++;
        mods++;
        return true;
    }

    /** Leaves an empty row, so the others keep their place and order. */
    boolean remove(Entity entity) {
        Boxed boxed = (Boxed) entity;
        if (boxed.rustcore$table() != this) return false;
        int row = boxed.rustcore$row();
        // The section's List.remove took the first entity equal to this one (Entity.equals: same id), maybe another one.
        for (int i = 0; i < row; i++) {
            if (entities[i] != null && entity.equals(entities[i])) return false;
        }
        changing();
        boxed.rustcore$place(null, 0);
        gone[row] = entity;
        goneAt[row] = mods;
        entities[row] = null;
        UNSAFE.putDouble(address + row * 8L, Double.NaN);
        alive--;
        mods++;
        return true;
    }

    void close() {
        changing();
        for (int i = 0; i < rows; i++) {
            if (entities[i] != null) ((Boxed) entities[i]).rustcore$place(null, 0);
        }
        entities = gone = NONE;
        rows = alive = capacity = 0;
        mods++;
        cleanable.clean();
    }

    /** Also drops the empty rows. */
    private void resize(int newCapacity) {
        Entity[] old = entities;
        int oldRows = rows;
        Cleaner.Cleanable oldMemory = cleanable;
        Memory memory = new Memory(newCapacity);
        cleanable = CLEANER.register(this, memory);
        address = memory.address;
        capacity = newCapacity;
        entities = new Entity[newCapacity];
        gone = new Entity[newCapacity];
        goneAt = new int[newCapacity];
        rows = 0;
        for (int i = 0; i < oldRows; i++) {
            if (old[i] == null) continue;
            entities[rows] = old[i];
            ((Boxed) old[i]).rustcore$place(this, rows);
            write(rows++, old[i].getBoundingBox());
        }
        if (oldMemory != null) oldMemory.clean();
    }

    /** True when this thread may change the table. Any other thread only marks it as out of date. */
    boolean mine() {
        Thread thread = Thread.currentThread();
        // A region only moves its own entities, or stops all others before.
        if (thread == owner || thread instanceof RegionThread) return true;
        if (Crowd.FREE && regionOwns()) return true;
        stale = true;
        return false;
    }

    /** Another thread could write into memory that is being freed, so it only marks the table as out of date. */
    public void moved(int row, AABB box) {
        if (!mine()) return;
        write(row, box);
        mods++;
    }

    private void write(int row, AABB box) {
        long p = address + row * 8L;
        long column = capacity * 8L;
        // The caller tests every match again in Java, so an unusual box only has to match always.
        boolean plain = box != null && box.getClass() == AABB.class;
        UNSAFE.putDouble(p, plain ? box.minX : Double.NEGATIVE_INFINITY);
        UNSAFE.putDouble(p + column, plain ? box.minY : Double.NEGATIVE_INFINITY);
        UNSAFE.putDouble(p + 2 * column, plain ? box.minZ : Double.NEGATIVE_INFINITY);
        UNSAFE.putDouble(p + 3 * column, plain ? box.maxX : Double.POSITIVE_INFINITY);
        UNSAFE.putDouble(p + 4 * column, plain ? box.maxY : Double.POSITIVE_INFINITY);
        UNSAFE.putDouble(p + 5 * column, plain ? box.maxZ : Double.POSITIVE_INFINITY);
    }

    /** The entities whose box touches the given one, in section order. Null when Rust reports an error. */
    Entity[] find(AABB q, boolean rust) {
        Thread thread = Thread.currentThread();
        long found = (thread instanceof RegionThread worker ? worker.rows : Crowd.FREE && thread instanceof rustcore.free.RegionThread ? FREE_ROWS.get() : SERVER).atLeast(rows, capacity);
        int count = rust ? NativeLib.boxes(address, capacity, rows, found, q.minX, q.minY, q.minZ, q.maxX, q.maxY, q.maxZ) : findInJava(q, found);
        if (count < 0) return null;
        if (count == 0) return NONE;
        Entity[] result = new Entity[count];
        for (int i = 0; i < count; i++) {
            result[i] = entities[UNSAFE.getInt(found + i * 4L)];
        }
        return result;
    }

    private int findInJava(AABB q, long found) {
        int count = 0;
        long column = capacity * 8L;
        for (int row = 0; row < rows; row++) {
            long p = address + row * 8L;
            if (UNSAFE.getDouble(p) < q.maxX && UNSAFE.getDouble(p + 3 * column) > q.minX
                && UNSAFE.getDouble(p + column) < q.maxY && UNSAFE.getDouble(p + 4 * column) > q.minY
                && UNSAFE.getDouble(p + 2 * column) < q.maxZ && UNSAFE.getDouble(p + 5 * column) > q.minZ) {
                UNSAFE.putInt(found + 4L * count++, row);
            }
        }
        return count;
    }

    @Override
    public String toString() {
        return "BoxTable[" + alive + " of " + rows + " rows] " + Arrays.toString(Arrays.copyOf(entities, Math.min(rows, 5)));
    }
}
