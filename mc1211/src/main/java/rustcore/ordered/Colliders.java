package rustcore.ordered;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.EntityGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import rustcore.Platform;
import rustcore.RustCore;

/**
 * Counts the entities that can be collided with, per entity section and per level, so that Entity.collide may skip a
 * getEntityCollisions walk that can only return List.of().
 *
 * <p>The skip is exact: a candidate passes only when its class overrides canBeCollidedWith (counted here) or when the querying class
 * overrides canCollideWith (then no skip). Multipart entities stop every skip in their level. The walk is still counted in the
 * profiler. A foreign mixin on any method this relies on, or a level class that replaces the lookups, means no skip.
 */
public final class Colliders {
    /** Set by Audit after a mismatch to disable skipping for the rest of the run. */
    public static volatile boolean off;

    public interface Section {
        int rustcore$collidable();

        void rustcore$collidable(int count);

        long rustcore$key();

        void rustcore$key(long key);

        Object rustcore$holder();

        void rustcore$holder(Object holder);
    }

    static final String[] CAN_BE = {"canBeCollidedWith", "m_5829_", "method_30948", "isCollidable"};
    static final String[] CAN_COLLIDE = {"canCollideWith", "m_7337_", "method_30949", "collidesWith"};
    private static final String[] COLLIDE = {"collide", "m_20272_", "method_17835", "adjustMovementForCollisions"};
    private static final String[] GET_ENTITY_COLLISIONS = {"getEntityCollisions", "m_183134_", "method_20743"};
    private static final String[] GET_ENTITIES = {"getEntities", "m_6249_", "m_45933_", "m_142425_", "m_261153_", "m_260826_", "m_142646_", "method_8333", "method_18023", "method_8335",
        "method_31592", "getEntityLookup", "method_47574", "method_47575", "getPartEntities", "dragonParts", "method_65097",
        "getOtherEntities", "getEntitiesByClass", "getEntitiesByType", "getNonSpectatingEntities", "collectEntitiesByType"};
    private static final String[] SECTION = {"add", "remove", "getEntities", "m_188346_", "m_188355_", "m_188348_", "m_260830_", "method_31764", "method_31767", "method_31762", "method_31765", "method_31766", "forEach", "stream"};
    private static final String[] STORAGE = {"getEntities", "forEachAccessibleNonEmptySection", "m_188362_", "m_261111_", "m_261191_", "method_31777", "method_31773", "method_31783", "forEachInBox", "forEachIntersects"};
    private static final String[] GETTER = {"get", "m_142232_", "m_142137_", "method_31807", "method_31805", "forEachIntersects"};

    private static final Method CAN_BE_METHOD = find(CAN_BE, Entity.class);
    private static final Method CAN_COLLIDE_METHOD = find(CAN_COLLIDE, Entity.class);
    private static final ClassValue<Boolean> COLLIDABLE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return overrides(type, CAN_BE_METHOD);
        }
    };
    private static final ClassValue<Boolean> PICKY = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return overrides(type, CAN_COLLIDE_METHOD);
        }
    };
    private static final ClassValue<Boolean> PLAIN_LEVEL = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                Method a = type.getMethod(name(GET_ENTITY_COLLISIONS, Entity.class, AABB.class), Entity.class, AABB.class);
                Method b = type.getMethod(name(new String[] {"getEntities", "m_6249_", "method_8333", "method_18023", "method_8335"}, Entity.class, AABB.class, java.util.function.Predicate.class),
                    Entity.class, AABB.class, java.util.function.Predicate.class);
                boolean plain = a.getDeclaringClass().getName().startsWith("net.minecraft.") && b.getDeclaringClass() == Level.class;
                if (!plain) RustCore.LOG.info("[ruby] ordered colliders: level class {} replaces getEntities or getEntityCollisions, no skip there", type.getName());
                return plain;
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        }
    };

    private static volatile String gate;
    private static volatile Holder[] holders = new Holder[0];

    private Colliders() {}

    /** Immutable open-addressed table of sections holding collidable entities.
     * A key may appear twice briefly during section replacement, so lookups scan all matching entries. */
    static final class Table {
        static final Table EMPTY = new Table(new Section[0]);
        final Section[] all;
        final long[] keys;
        final Section[] slots;
        final int mask;

        Table(Section[] all) {
            this.all = all;
            int capacity = Integer.highestOneBit(Math.max(4, all.length * 2) - 1) << 1;
            keys = new long[capacity];
            slots = new Section[capacity];
            mask = capacity - 1;
            for (Section s : all) {
                long key = s.rustcore$key();
                int i = index(key);
                while (slots[i] != null) i = (i + 1) & mask;
                keys[i] = key;
                slots[i] = s;
            }
        }

        int index(long key) {
            return (int) it.unimi.dsi.fastutil.HashCommon.mix(key) & mask;
        }

        boolean counted(long key) {
            for (int i = index(key); slots[i] != null; i = (i + 1) & mask) if (keys[i] == key && slots[i].rustcore$collidable() > 0) return true;
            return false;
        }
    }

    /** Per-level collidable section table and multipart count; mutated under its lock, read lock-free. */
    static final class Holder {
        final WeakReference<Level> level;
        volatile Table table = Table.EMPTY;
        volatile int multipart;
        volatile boolean broken;

        Holder(Level level) {
            this.level = new WeakReference<>(level);
        }

        synchronized void add(Section s) {
            Section[] all = table.all;
            Section[] more = Arrays.copyOf(all, all.length + 1);
            more[all.length] = s;
            table = new Table(more);
        }

        synchronized void remove(Section s) {
            Section[] all = table.all;
            for (int i = 0; i < all.length; i++) {
                if (all[i] != s) continue;
                Section[] less = new Section[all.length - 1];
                System.arraycopy(all, 0, less, 0, i);
                System.arraycopy(all, i + 1, less, i, all.length - i - 1);
                table = new Table(less);
                return;
            }
        }
    }

    /** True only when vanilla would find no entity passing self.canCollideWith in box. */
    public static boolean noneNear(Level level, Entity self, AABB box) {
        if (off || !open()) return false;
        // Vanilla returns before the profiler count on tiny boxes.
        if (box.getSize() < 1.0E-7) return false;
        if (self == null || PICKY.get(self.getClass()) || !PLAIN_LEVEL.get(level.getClass())) return false;
        Holder h = holder(level, false);
        if (h == null) return true;
        if (h.broken || h.multipart > 0) return false;
        Table table = h.table;
        Section[] all = table.all;
        if (all.length == 0) return true;
        // Conservative section range matching EntitySectionStorage.forEachAccessibleNonEmptySection.
        int x1 = SectionPos.posToSectionCoord(box.minX - 3.0), x2 = SectionPos.posToSectionCoord(box.maxX + 3.0);
        int y1 = SectionPos.posToSectionCoord(box.minY - 5.0), y2 = SectionPos.posToSectionCoord(box.maxY + 1.0);
        int z1 = SectionPos.posToSectionCoord(box.minZ - 3.0), z2 = SectionPos.posToSectionCoord(box.maxZ + 3.0);
        long cells = (long) (x2 - x1 + 1) * (y2 - y1 + 1) * (z2 - z1 + 1);
        if (cells <= all.length) {
            for (int x = x1; x <= x2; x++) {
                for (int z = z1; z <= z2; z++) {
                    for (int y = y1; y <= y2; y++) if (table.counted(SectionPos.asLong(x, y, z))) return false;
                }
            }
            return true;
        }
        for (Section s : all) {
            long key = s.rustcore$key();
            int x = SectionPos.x(key), y = SectionPos.y(key), z = SectionPos.z(key);
            if (x >= x1 && x <= x2 && y >= y1 && y <= y2 && z >= z1 && z <= z2 && s.rustcore$collidable() > 0) return false;
        }
        return true;
    }

    public static void added(Entity e) {}

    public static void removed(Entity e) {}

    /** Mixin hook from EntitySection.add; records collidable/multipart entities by section key. */
    public static void added(Section s, Entity e) {
        boolean multi = Platform.get().partsInEntitySearch(e);
        if (!multi && !COLLIDABLE.get(e.getClass())) return;
        Holder h = s.rustcore$holder() instanceof Holder known ? known : holder(e.level(), true);
        synchronized (h) {
            if (multi) h.multipart++;
            int n = s.rustcore$collidable();
            if (n == 0) {
                s.rustcore$key(SectionPos.asLong(e.blockPosition()));
                s.rustcore$holder(h);
                h.add(s);
            }
            s.rustcore$collidable(n + 1);
        }
    }

    /** Mixin hook from EntitySection.remove; marks level broken if counts underflow. */
    public static void removed(Section s, Entity e) {
        boolean multi = Platform.get().partsInEntitySearch(e);
        if (!multi && !COLLIDABLE.get(e.getClass())) return;
        if (!(s.rustcore$holder() instanceof Holder h)) {
            Holder level = holder(e.level(), true);
            level.broken = true;
            return;
        }
        synchronized (h) {
            if (multi && --h.multipart < 0) h.broken = true;
            int n = s.rustcore$collidable() - 1;
            if (n < 0) {
                h.broken = true;
                n = 0;
            }
            s.rustcore$collidable(n);
            if (n == 0) h.remove(s);
        }
    }

    private static Holder holder(Level level, boolean make) {
        for (Holder h : holders) if (h.level.get() == level) return h;
        if (!make) return null;
        synchronized (Colliders.class) {
            for (Holder h : holders) if (h.level.get() == level) return h;
            Holder made = new Holder(level);
            Holder[] all = holders;
            int alive = 0;
            Holder[] next = new Holder[all.length + 1];
            for (Holder h : all) if (h.level.get() != null) next[alive++] = h;
            next[alive++] = made;
            holders = Arrays.copyOf(next, alive);
            return made;
        }
    }

    private static boolean open() {
        String g = gate;
        if (g == null) {
            synchronized (Colliders.class) {
                if ((g = gate) == null) gate = g = check();
            }
        }
        return g.isEmpty();
    }

    private static String check() {
        String why;
        if (CAN_BE_METHOD == null || CAN_COLLIDE_METHOD == null) {
            why = "canBeCollidedWith or canCollideWith not found";
        } else if (!((Object) new EntitySection<Entity>(Entity.class, Visibility.TRACKED) instanceof Section)) {
            why = "the section counts are not in EntitySection";
        } else {
            Set<String> foreign = Audit.foreign(new Class<?>[] {Entity.class, LivingEntity.class}, concat(COLLIDE, GET_ENTITY_COLLISIONS, CAN_BE, CAN_COLLIDE));
            Class<?> server = serverLevel();
            foreign.addAll(Audit.foreign(server == null ? new Class<?>[] {Level.class, EntityGetter.class} : new Class<?>[] {server, EntityGetter.class}, concat(GET_ENTITY_COLLISIONS, GET_ENTITIES)));
            foreign.addAll(Audit.foreign(new Class<?>[] {EntitySection.class}, SECTION));
            foreign.addAll(Audit.foreign(new Class<?>[] {EntitySectionStorage.class}, STORAGE));
            foreign.addAll(Audit.foreign(new Class<?>[] {LevelEntityGetterAdapter.class}, GETTER));
            why = foreign.isEmpty() ? "" : "changed by " + foreign;
        }
        RustCore.LOG.info("[ruby] ordered colliders: {}", why.isEmpty() ? "on" : "off, " + why);
        return why;
    }

    private static Class<?> serverLevel() {
        try {
            return net.minecraft.server.level.ServerLevel.class;
        } catch (LinkageError e) {
            return null;
        }
    }

    static String[] concat(String[]... parts) {
        return Arrays.stream(parts).flatMap(Arrays::stream).toArray(String[]::new);
    }

    private static Method find(String[] names, Class<?>... args) {
        for (String n : names) {
            try {
                return Entity.class.getMethod(n, args);
            } catch (NoSuchMethodException e) {
            }
        }
        return null;
    }

    private static String name(String[] names, Class<?>... args) throws NoSuchMethodException {
        for (String n : names) {
            try {
                Level.class.getMethod(n, args);
                return n;
            } catch (NoSuchMethodException e) {
            }
        }
        throw new NoSuchMethodException(names[0]);
    }

    private static boolean overrides(Class<?> type, Method base) {
        if (base == null) return true;
        try {
            return type.getMethod(base.getName(), base.getParameterTypes()).getDeclaringClass() != Entity.class;
        } catch (ReflectiveOperationException | LinkageError e) {
            return true;
        }
    }

    public static boolean picky(Entity self) {
        return PICKY.get(self.getClass());
    }
}
