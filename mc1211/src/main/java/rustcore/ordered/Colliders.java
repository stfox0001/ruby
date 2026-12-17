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
 * C2 (plan 5.1): counts the entities that can be collided with, per entity section and per level, so that Entity.collide may skip a
 * getEntityCollisions walk that can only return List.of(). Frozen interface (noneNear, added, removed); additions: the section
 * interface and the section-aware added/removed the mixin calls, {@link #off}, the gates. Owner: part A.
 *
 * <p>What vanilla 1.20.1 does (EntityGetter.getEntityCollisions, Forge 47.4 identical up to the part entities): box size below
 * 1e-7 gives List.of() at once; otherwise Level.getEntities(self, box.inflate(1e-7), NO_SPECTATORS.and(self::canCollideWith)) counts
 * "getEntities" in the profiler, walks the accessible non-empty entity sections from (minX-2, minY-4, minZ-2) to (maxX+2, maxY,
 * maxZ+2) in section coordinates, tests every entity whose box touches, the dragon's parts with their dragon (vanilla) or all part
 * entities of the level (Forge), and returns List.of() when nothing passed. canCollideWith(o) is o.canBeCollidedWith() &&
 * !isPassengerOfSameVehicle(o), and Entity.canBeCollidedWith is false.
 *
 * <p>Why the skip is exact: a candidate can only pass when its class overrides canBeCollidedWith (counted here, on every
 * EntitySection add and remove) or when the querying class overrides canCollideWith (then no skip). Multipart entities, whose parts
 * are tested outside their section on Forge, stop every skip in their level while one exists. A skip happens only when no counted
 * section lies in the walked range (taken one block wider), and it still counts "getEntities" in the profiler, so profiler output
 * is the same. The calls it leaves out (isSpectator, canBeCollidedWith of classes that do not override it, the passenger test,
 * the box tests) only read. Gates: a foreign mixin on any method this relies on, or a level class that replaces getEntities or
 * getEntityCollisions, means no skip.
 */
public final class Colliders {
    /** Set by Audit after a mismatch: no skip for the rest of the run. */
    public static volatile boolean off;

    /** What EntitySection gets from CollidableCountMixin. */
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
    /** Level and EntityGetter: getEntities(Entity, AABB, Predicate) and its overloads, getEntities() (the getter). */
    private static final String[] GET_ENTITIES = {"getEntities", "m_6249_", "m_45933_", "m_142425_", "m_261153_", "m_260826_", "m_142646_", "method_8333", "method_18023", "method_8335",
        "method_31592", "getEntityLookup", "method_47574", "method_47575", "getPartEntities", "dragonParts", "method_65097",
        "getOtherEntities", "getEntitiesByClass", "getEntitiesByType", "getNonSpectatingEntities", "collectEntitiesByType"};
    private static final String[] SECTION = {"add", "remove", "getEntities", "m_188346_", "m_188355_", "m_188348_", "m_260830_", "method_31764", "method_31767", "method_31762", "method_31765", "method_31766", "forEach", "stream"};
    private static final String[] STORAGE = {"getEntities", "forEachAccessibleNonEmptySection", "m_188362_", "m_261111_", "m_261191_", "method_31777", "method_31773", "method_31783", "forEachInBox", "forEachIntersects"};
    /** LevelEntityGetter.get(AABB, Consumer) and get(EntityTypeTest, AABB, AbortableIterationConsumer): mojmap, SRG, intermediary, yarn. */
    private static final String[] GETTER = {"get", "m_142232_", "m_142137_", "method_31807", "method_31805", "forEachIntersects"};

    private static final Method CAN_BE_METHOD = find(CAN_BE);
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

    /** null while the gates are not checked yet, then the reason the kind is off ("" = open). */
    private static volatile String gate;
    private static volatile Holder[] holders = new Holder[0];

    private Colliders() {}

    /**
     * The sections of a level that hold a counted entity, by section key: open addressing with linear probing, never changed after
     * it is made (a new one is published for every change, as the array before it). A key may appear twice (an old section and a
     * new one at the same place for a moment); a lookup checks every entry of its key.
     */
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

        /** Whether a section at this key holds a counted entity now. */
        boolean counted(long key) {
            for (int i = index(key); slots[i] != null; i = (i + 1) & mask) if (keys[i] == key && slots[i].rustcore$collidable() > 0) return true;
            return false;
        }
    }

    /** Per level: the sections that hold a counted entity, and the multipart entities. Changed under its own lock; read without. */
    static final class Holder {
        final WeakReference<Level> level;
        volatile Table table = Table.EMPTY;
        volatile int multipart;
        /** A count went below zero: something was not seen, never skip again in this level. */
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

    /** True only when the original would visit no entity that can pass canCollideWith of {@code self} for this box. */
    public static boolean noneNear(Level level, Entity self, AABB box) {
        if (off || !open()) return false;
        // Vanilla returns before the profiler count; the original does that just as fast.
        if (box.getSize() < 1.0E-7) return false;
        if (self == null || PICKY.get(self.getClass()) || !PLAIN_LEVEL.get(level.getClass())) return false;
        Holder h = holder(level, false);
        if (h == null) return true;
        if (h.broken || h.multipart > 0) return false;
        Table table = h.table;
        Section[] all = table.all;
        if (all.length == 0) return true;
        // The walked range of EntitySectionStorage.forEachAccessibleNonEmptySection for box.inflate(1e-7), one block wider.
        int x1 = SectionPos.posToSectionCoord(box.minX - 3.0), x2 = SectionPos.posToSectionCoord(box.maxX + 3.0);
        int y1 = SectionPos.posToSectionCoord(box.minY - 5.0), y2 = SectionPos.posToSectionCoord(box.maxY + 1.0);
        int z1 = SectionPos.posToSectionCoord(box.minZ - 3.0), z2 = SectionPos.posToSectionCoord(box.maxZ + 3.0);
        // Only the sections of the walked range, so the cost does not grow with the carts, boats and shulkers elsewhere in the level;
        // a range with more sections than the table has entries is cheaper to check entry by entry.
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

    /** Frozen stub signature; the mixin calls {@link #added(Section, Entity)}, which knows the section. */
    public static void added(Entity e) {}

    /** Frozen stub signature; the mixin calls {@link #removed(Section, Entity)}. */
    public static void removed(Entity e) {}

    /** From EntitySection.add, after the entity is in. The section key is the one the entity managers use: its block position's. */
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

    /** From EntitySection.remove, when the entity was there. */
    public static void removed(Section s, Entity e) {
        boolean multi = Platform.get().partsInEntitySearch(e);
        if (!multi && !COLLIDABLE.get(e.getClass())) return;
        if (!(s.rustcore$holder() instanceof Holder h)) {
            // Counted entities always find their holder; this one was not seen arriving.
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

    /** The gates, checked once (they read class files of other mods' mixins). */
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
            return Class.forName("net.minecraft.server.level.ServerLevel", false, Level.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    static String[] concat(String[]... parts) {
        return Arrays.stream(parts).flatMap(Arrays::stream).toArray(String[]::new);
    }

    /** Entity's method with one of these names (the runtime one exists, the others not). */
    private static Method find(String[] names, Class<?>... args) {
        for (String n : names) {
            try {
                return Entity.class.getMethod(n, args);
            } catch (NoSuchMethodException e) {
                // Another naming.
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
                // Another naming.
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

    /** For the mixin: whether this querying entity class may ever be skipped (cheap, cached). */
    public static boolean picky(Entity self) {
        return PICKY.get(self.getClass());
    }
}
