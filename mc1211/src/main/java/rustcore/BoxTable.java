package rustcore;

import java.lang.ref.Cleaner;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import rustcore.region.RegionThread;
import sun.misc.Unsafe;

/** Native SoA table of entity bounding boxes for one crowded section, in section order.
 * Owned by the server thread or the region owning the section; non-owners only mark it stale. */
public final class BoxTable {
    private static final Unsafe UNSAFE = SettledFluids.UNSAFE;
    private static final Cleaner CLEANER = Cleaner.create();
    private static final Entity[] NONE = {};
    private static final Rows SERVER = new Rows();
    private static final ThreadLocal<Rows> FREE_ROWS = ThreadLocal.withInitial(Rows::cleaned);

    /** Per-thread scratch buffer for matched row indices, freed by Cleaner when a thread exits. */
    public static final class Rows {
        private long address;
        private int size;
        private long[] cleaned;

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

    /** Static Cleaner action; must not hold a reference to the owning BoxTable. */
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
    private final rustcore.free.FreeLevel free;
    private final long land;
    volatile boolean stale;
    int mods;
    private Before before;

    private Entity[] gone;
    private int[] goneAt;

    /** Lazy snapshot of section entities at search start, populated only if a callback mutates the table. */
    static final class Before {
        private Entity[] entities;
        private Entity[] gone;
        private int[] goneAt;
        private int rows;
        private int mods;

        boolean set() {
            return entities != null;
        }

        Entity[] entities() {
            List<Entity> was = new ArrayList<>(rows);
            for (int i = 0; i < rows; i++) {
                if (entities[i] != null) was.add(entities[i]);
                else if (goneAt[i] - mods >= 0) was.add(gone[i]);
            }
            return was.toArray(new Entity[0]);
        }
    }

    Before before() {
        if (before == null) before = new Before();
        return before;
    }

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

    /** Builds a land-tagged table so free region threads can verify ownership; null if entities span lands. */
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

    /** True on the free region thread owning this land (land ownership only changes while all regions are parked). */
    boolean regionOwns() {
        return free != null && Thread.currentThread() instanceof rustcore.free.RegionThread && free.zoneOfSection(land) == rustcore.free.RegionData.current();
    }

    int size() {
        return alive;
    }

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

    boolean remove(Entity entity) {
        Boxed boxed = (Boxed) entity;
        if (boxed.rustcore$table() != this) return false;
        int row = boxed.rustcore$row();
        // Reject if an earlier equal entity exists because List.remove removes the first equal entry.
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

    /** Returns true if this thread may mutate the table; otherwise marks it stale so non-owners never touch freeing memory. */
    boolean mine() {
        Thread thread = Thread.currentThread();
        if (thread == owner || thread instanceof RegionThread) return true;
        if (Crowd.FREE && regionOwns()) return true;
        stale = true;
        return false;
    }

    public void moved(int row, AABB box) {
        if (!mine()) return;
        write(row, box);
        mods++;
    }

    private void write(int row, AABB box) {
        long p = address + row * 8L;
        long column = capacity * 8L;
        // Non-standard AABB subclasses are stored as infinite so Java re-tests them.
        boolean plain = box != null && box.getClass() == AABB.class;
        UNSAFE.putDouble(p, plain ? box.minX : Double.NEGATIVE_INFINITY);
        UNSAFE.putDouble(p + column, plain ? box.minY : Double.NEGATIVE_INFINITY);
        UNSAFE.putDouble(p + 2 * column, plain ? box.minZ : Double.NEGATIVE_INFINITY);
        UNSAFE.putDouble(p + 3 * column, plain ? box.maxX : Double.POSITIVE_INFINITY);
        UNSAFE.putDouble(p + 4 * column, plain ? box.maxY : Double.POSITIVE_INFINITY);
        UNSAFE.putDouble(p + 5 * column, plain ? box.maxZ : Double.POSITIVE_INFINITY);
    }

    /** Returns entities intersecting q in section order, or null if native search fails. */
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
