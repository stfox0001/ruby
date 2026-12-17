package rustcore;

import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.phys.AABB;
import rustcore.ordered.Kind;
import rustcore.ordered.Ordered;
import rustcore.ordered.OrderedFlag;
import rustcore.region.Phase;
import rustcore.region.RegionThread;

/**
 * Faster search for entities near a place. Only the list of candidates gets shorter: the original loops still test every
 * candidate themselves, so their rules, and what mods add to them, stay in force.
 */
public final class Crowd {
    /** Below this, looking at each entity is as fast. */
    private static final int MIN = 16;
    /** Lower than MIN, so a section at the limit does not build its table again and again. */
    private static final int KEEP = 8;

    private static Mode mode = Mode.OFF;
    private static Thread serverThread;
    private static boolean rustReady;
    private static final Set<Class<?>> UNUSUAL = new HashSet<>();
    private static long unusual, checks, mismatches, nearestChecks, nearestMismatches;
    private static final Counts ALL = new Counts();
    private static long lastReport = System.nanoTime(), reportedSearches;
    /** Shadow mode: the comparisons may use only a share of the time (ShadowBudget); the original runs alone in between. */
    private static final ShadowBudget NEAR_BUDGET = new ShadowBudget("searches"), NEAREST_BUDGET = new ShadowBudget("nearest");

    /** Each region counts for itself: sums of several threads would lose numbers and slow the cores down. */
    public static final class Counts {
        private long searches, looked, matches, built, dropped, tests, testsSaved, errors;
        /** Stage 0 only: what the report already took over from a free region thread's counts. */
        private final long[] reported = new long[8];

        private long value(int i) {
            return switch (i) {
                case 0 -> searches;
                case 1 -> looked;
                case 2 -> matches;
                case 3 -> built;
                case 4 -> dropped;
                case 5 -> tests;
                case 6 -> testsSaved;
                default -> errors;
            };
        }
    }

    /** Stage 0: how much field i of all free region threads' counts grew since the last report. Server thread only. */
    private static long freeDelta(int i) {
        long sum = 0;
        for (Counts c : FREE_COUNTS) {
            long v = c.value(i);
            sum += v - c.reported[i];
            c.reported[i] = v;
        }
        return sum;
    }

    /**
     * Ordered stage 0: free region threads (rustcore.free.RegionThread) search and keep the tables of
     * the entity sections whose land their own region owns at this moment (FreeLevel.zoneOfSection; land changes only in the window,
     * while every region is parked). Every other table they leave alone, as before: they walk the plain list and only mark the table
     * as out of date when they change its section. A constant: with -Druby.ordered off (the default) or kind crowd off, every
     * test of it is false and this class behaves exactly as before.
     */
    public static final boolean FREE = OrderedFlag.kind(Kind.CROWD);
    /** Stage 0: the counts of each free region thread, summed only by the report (each thread writes only its own). */
    private static final java.util.List<Counts> FREE_COUNTS = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final ThreadLocal<Counts> FREE_COUNT = ThreadLocal.withInitial(() -> {
        Counts c = new Counts();
        FREE_COUNTS.add(c);
        return c;
    });

    private Crowd() {}

    private static Counts counts() {
        Thread thread = Thread.currentThread();
        if (FREE && thread instanceof rustcore.free.RegionThread) return FREE_COUNT.get();
        return thread instanceof RegionThread worker ? worker.crowd : ALL;
    }

    /** Stage 0: a free region thread inside a region tick, with kind crowd allowed now (switch, kind, this tick of the pay model). */
    private static boolean freeSearch() {
        return Thread.currentThread() instanceof rustcore.free.RegionThread && rustcore.free.RegionData.current() != null && Ordered.kindOn(Kind.CROWD);
    }

    /** Stage 0: whether this free region thread's region owns the land of these entities (the first one tells: all are in one section). */
    private static boolean ownLand(Collection<?> all) {
        Iterator<?> it = all.iterator();
        if (!it.hasNext() || !(it.next() instanceof Entity e)) return false;
        rustcore.free.FreeLevel fl = rustcore.free.FreeLevel.of(e.level());
        return fl != null && fl.zoneAt(e.getBlockX(), e.getBlockZ()) == rustcore.free.RegionData.current();
    }

    /** Takes over what a worker has counted. */
    public static void add(Counts c) {
        ALL.searches += c.searches;
        ALL.looked += c.looked;
        ALL.matches += c.matches;
        ALL.built += c.built;
        ALL.dropped += c.dropped;
        ALL.tests += c.tests;
        ALL.testsSaved += c.testsSaved;
        ALL.errors += c.errors;
        c.searches = c.looked = c.matches = c.built = c.dropped = c.tests = c.testsSaved = c.errors = 0;
    }

    /** A table made by a region belongs to the server thread again when the regions are done. */
    static Thread owner() {
        Thread thread = Thread.currentThread();
        return thread instanceof RegionThread || FREE && thread instanceof rustcore.free.RegionThread ? serverThread : thread;
    }

    static void start(Thread thread) {
        serverThread = thread;
        if (SettledFluids.UNSAFE == null) return;
        String problem = Mode.CURRENT == Mode.OFF || Mode.CURRENT == Mode.JAVA ? "not asked for" : NativeLib.load();
        rustReady = problem == null;
        use(Mode.feature("crowd"));
    }

    static void stop() {
        mode = Mode.OFF;
        serverThread = null;
    }

    static int use(Mode wanted) {
        report(true);
        if (SettledFluids.UNSAFE == null) return 0;
        if (wanted == Mode.RUST && !rustReady) {
            rustReady = NativeLib.load() == null;
            if (!rustReady) wanted = Mode.JAVA;
        }
        mode = wanted;
        RustCore.LOG.info("[ruby] crowd mode {}, Rust library {}", mode, rustReady);
        return 1;
    }

    /** What EntitySection gets from the mixin. */
    public interface Section {
        BoxTable rustcore$table();

        void rustcore$table(BoxTable table);
    }

    /** Replaces the iterator over a section. {@code list} is what would be walked, {@code all} everything in the section. */
    @SuppressWarnings("unchecked")
    public static <T> Iterator<T> near(Section section, Collection<?> all, Collection<T> list, Class<?> type, AABB box) {
        if (mode == Mode.OFF || list.size() < MIN || Thread.currentThread() != serverThread && (mode == Mode.SHADOW || !Phase.worker()) && !(FREE && mode != Mode.SHADOW && freeSearch())) return plain(list);
        if (mode != Mode.SHADOW) return search(section, all, list, type, box);
        if (!NEAR_BUDGET.allow()) return plain(list);
        long start = System.nanoTime();
        try {
            return search(section, all, list, type, box);
        } finally {
            NEAR_BUDGET.spent(start);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> Iterator<T> search(Section section, Collection<?> all, Collection<T> list, Class<?> type, AABB box) {
        BoxTable table = section.rustcore$table();
        // Stage 0: a free region thread uses, drops and builds only tables of its own land; any other is left to its owner.
        if (FREE && Thread.currentThread() instanceof rustcore.free.RegionThread && (table != null ? !table.regionOwns() : !ownLand(all))) return plain(list);
        if (table != null && (table.stale || table.size() != all.size())) {
            drop(section, table);
            table = null;
        }
        if (table == null) {
            table = build(all);
            if (table == null) return plain(list);
            section.rustcore$table(table);
        }
        Entity[] found = table.find(box, mode != Mode.JAVA && rustReady);
        Counts counts = counts();
        if (found == null) {
            counts.errors++;
            return plain(list);
        }
        counts.searches++;
        counts.looked += list.size();
        counts.matches += found.length;
        if (mode == Mode.SHADOW) {
            check(table, list, type, box, found);
            return list.iterator();
        }
        // Stage 0 audit (-Druby.ordered=audit): a free region thread compares the table's answer with the plain walk and walks
        // the plain list, so audit changes nothing.
        if (FREE && OrderedFlag.AUDIT && Thread.currentThread() instanceof rustcore.free.RegionThread) {
            auditFree(list, type, box, found, table);
            return plain(list);
        }
        if (!Phase.worker()) return new Checked<>(found, type, list, table);
        return (Iterator<T>) (type == null ? new Found(found) : new FoundOfType(found, type));
    }

    /** A worker may have to wait inside the loop while others change what they own, so it walks a copy. */
    @SuppressWarnings("unchecked")
    private static <T> Iterator<T> plain(Collection<T> list) {
        return Phase.worker() && !list.isEmpty() ? (Iterator<T>) new Found(list.toArray(new Entity[0])) : list.iterator();
    }

    private static BoxTable build(Collection<?> all) {
        // A client world in the same process has its own thread and must not share tables.
        for (Object o : all) {
            if (!(o instanceof Entity e) || e.level().isClientSide() || ((Boxed) e).rustcore$table() != null) return null;
        }
        BoxTable table = FREE ? BoxTable.inLand(all) : new BoxTable(all.size());
        if (table == null) return null;
        for (Object o : all) {
            if (!table.add((Entity) o)) {
                table.close();
                return null;
            }
        }
        counts().built++;
        return table;
    }

    public static void added(Section section, Object entity) {
        BoxTable table = section.rustcore$table();
        if (table != null && table.mine() && (table.stale || !(entity instanceof Entity e && table.add(e)))) drop(section, table);
    }

    public static void removed(Section section, Object entity) {
        BoxTable table = section.rustcore$table();
        if (table != null && table.mine() && (table.stale || !(entity instanceof Entity e && table.remove(e)) || table.size() < KEEP)) drop(section, table);
    }

    private static void drop(Section section, BoxTable table) {
        section.rustcore$table(null);
        table.close();
        counts().dropped++;
    }

    /** Stage 0 audit counts (free region threads, several at once). */
    private static final java.util.concurrent.atomic.AtomicLong FREE_AUDITS = new java.util.concurrent.atomic.AtomicLong(), FREE_MISMATCHES = new java.util.concurrent.atomic.AtomicLong();

    /** The entities of the plain list whose box touches the query, in list order (what the original loop keeps), against the table's. */
    private static void auditFree(Collection<?> list, Class<?> type, AABB box, Entity[] found, BoxTable table) {
        List<Object> expected = new ArrayList<>();
        for (Object o : list) if (((Entity) o).getBoundingBox().intersects(box)) expected.add(o);
        List<Object> actual = new ArrayList<>(found.length);
        for (Entity e : found) {
            if (type != null && !type.isInstance(e)) continue;
            // An unusual box always matches in the table; the original loop then rejects it, as this does.
            if (e.getBoundingBox().getClass() != AABB.class && !e.getBoundingBox().intersects(box)) continue;
            actual.add(e);
        }
        FREE_AUDITS.incrementAndGet();
        if (!actual.equals(expected) && FREE_MISMATCHES.incrementAndGet() <= 20) {
            RustCore.LOG.warn("[ruby] crowd free audit mismatch on {}: {} found, {} expected, type {}, {}", Thread.currentThread().getName(), actual.size(), expected.size(), type, table);
        }
    }

    private static void check(BoxTable table, Collection<?> list, Class<?> type, AABB box, Entity[] found) {
        List<Object> expected = new ArrayList<>();
        for (Object o : list) {
            if (((Entity) o).getBoundingBox().intersects(box)) expected.add(o);
        }
        for (Entity[] answer : new Entity[][] {found, table.find(box, false)}) {
            List<Object> actual = new ArrayList<>(Arrays.asList(answer));
            if (type != null) actual.removeIf(o -> !type.isInstance(o));
            checks++;
            // Boxes of a mod's own class always match here; the original loop then rejects them, as this does.
            actual.removeIf(o -> {
                AABB own = ((Entity) o).getBoundingBox();
                if (own.getClass() == AABB.class || own.intersects(box)) return false;
                unusual++;
                if (UNUSUAL.add(own.getClass())) RustCore.LOG.info("[ruby] own kind of box: {} of {}", own.getClass().getName(), o.getClass().getName());
                return true;
            });
            if (!actual.equals(expected) && mismatches++ < 20) {
                RustCore.LOG.warn("[ruby] crowd mismatch: {} found, {} expected, type {}, {}", actual.size(), expected.size(), type, table);
            }
        }
    }

    private static class Found implements Iterator<Entity> {
        final Entity[] found;
        int next;

        Found(Entity[] found) {
            this.found = found;
        }

        @Override
        public boolean hasNext() {
            return next < found.length;
        }

        @Override
        public Entity next() {
            if (next >= found.length) throw new NoSuchElementException();
            return found[next++];
        }
    }

    private static final class FoundOfType extends Found {
        private final Class<?> type;

        FoundOfType(Entity[] found, Class<?> type) {
            super(found);
            this.type = type;
        }

        @Override
        public boolean hasNext() {
            while (next < found.length && !type.isInstance(found[next])) next++;
            return next < found.length;
        }

        @Override
        public Entity next() {
            if (!hasNext()) throw new NoSuchElementException();
            return found[next++];
        }
    }

    /**
     * The matches of the table, as long as nothing changes the section. The original loop tests each entity when it gets there,
     * on the list's fail-fast iterator, and callbacks run inside the loop. When one of them moves, adds or removes an entity,
     * the walk goes on like that iterator from the same place: on the list itself, or, when the list was changed, ending or
     * throwing ConcurrentModificationException where the original would.
     */
    private static final class Checked<T> implements Iterator<T> {
        private final Entity[] found;
        private final Class<?> type;
        private final Collection<T> list;
        /** The section as the original iterator saw it (filled only when a list changes), and that iterator: it tells whether the list itself was changed. */
        private final BoxTable.Before before;
        private final Iterator<T> probe;
        private final BoxTable table;
        private final int mods;
        private int next;
        private Object last;
        private Iterator<T> live;
        /** Set when the list was changed: where the original iterator stands. */
        private int cursor = -1;

        Checked(Entity[] found, Class<?> type, Collection<T> list, BoxTable table) {
            this.found = found;
            this.type = type;
            this.list = list;
            this.table = table;
            mods = table.mods;
            before = table.before();
            probe = list.iterator();
        }

        private boolean original() {
            if (live == null && cursor < 0 && (table.mods != mods || table.stale)) {
                int at = -1;
                if (last != null) {
                    // Without a copy no list was changed through the table (only moves): the list is still the one walked.
                    Iterator<?> was = before.set() ? Arrays.asList(before.entities()).iterator() : list.iterator();
                    for (int i = 0; was.hasNext(); ) {
                        Object o = was.next();
                        if (o == last) {
                            at = i;
                            break;
                        }
                        if (type == null || type.isInstance(o)) i++;
                    }
                }
                boolean changed;
                try {
                    probe.next();
                    changed = false;
                } catch (ConcurrentModificationException e) {
                    changed = true;
                }
                if (changed) {
                    cursor = at + 1;
                } else {
                    live = list.iterator();
                    for (int i = 0; i <= at; i++) live.next();
                }
            }
            return live != null || cursor >= 0;
        }

        @Override
        public boolean hasNext() {
            if (original()) return live != null ? live.hasNext() : cursor != list.size();
            while (type != null && next < found.length && !type.isInstance(found[next])) next++;
            return next < found.length;
        }

        @Override
        @SuppressWarnings("unchecked")
        public T next() {
            if (original()) {
                if (live != null) return live.next();
                throw new ConcurrentModificationException();
            }
            if (!hasNext()) throw new NoSuchElementException();
            last = found[next++];
            return (T) last;
        }
    }

    /** ServerEntityGetter.getNearestEntity: every candidate is tested in list order (shadow only replays the shortened search to compare). */
    public static <T extends LivingEntity> T nearest(ServerLevel level, List<? extends T> list, TargetingConditions conditions, LivingEntity self, double x, double y, double z) {
        if (mode == Mode.OFF || mode == Mode.SHADOW && Phase.worker()) return plainNearest(level, list, conditions, self, x, y, z);
        if (mode == Mode.SHADOW) {
            if (!NEAREST_BUDGET.allow()) return plainNearest(level, list, conditions, self, x, y, z);
            long start = System.nanoTime();
            try {
                return shadowNearest(level, list, conditions, self, x, y, z);
            } finally {
                NEAREST_BUDGET.spent(start);
            }
        }
        // Modes rust/java still test every candidate in list order, like ServerEntityGetter.getNearestEntity: the test can post
        // LivingVisibilityEvent, fill the mob's Sensing cache or call mod selectors, so skipping it would not play like pure Forge.
        counts().tests += list.size();
        return plainNearest(level, list, conditions, self, x, y, z);
    }

    /**
     * Shadow: the original runs alone, so each candidate is tested once and in the original order (tests may post events or fill
     * sensing caches). The shortened search is then replayed on the recorded answers and only compared.
     */
    private static <T extends LivingEntity> T shadowNearest(ServerLevel level, List<? extends T> list, TargetingConditions conditions, LivingEntity self, double x, double y, double z) {
        boolean[] passed = new boolean[list.size()];
        double bestDistance = -1;
        T original = null;
        int i = 0;
        for (T t : list) {
            if (passed[i++] = conditions.test(level, self, t)) {
                double distance = t.distanceToSqr(x, y, z);
                if (bestDistance == -1 || distance < bestDistance) {
                    bestDistance = distance;
                    original = t;
                }
            }
        }
        Counts counts = counts();
        T best = null;
        bestDistance = -1;
        i = 0;
        for (T t : list) {
            boolean ok = passed[i++];
            double distance = 0;
            if (best != null) {
                distance = t.distanceToSqr(x, y, z);
                if (!(distance < bestDistance)) {
                    counts.testsSaved++;
                    continue;
                }
            }
            counts.tests++;
            if (!ok) continue;
            bestDistance = best == null ? t.distanceToSqr(x, y, z) : distance;
            best = t;
        }
        nearestChecks++;
        if (original != best && nearestMismatches++ < 20) RustCore.LOG.warn("[ruby] nearest mismatch for {}: {} instead of {}", self, best, original);
        return original;
    }

    /** The original. */
    private static <T extends LivingEntity> T plainNearest(ServerLevel level, List<? extends T> list, TargetingConditions conditions, LivingEntity self, double x, double y, double z) {
        double bestDistance = -1;
        T best = null;
        for (T t : list) {
            if (conditions.test(level, self, t)) {
                double distance = t.distanceToSqr(x, y, z);
                if (bestDistance == -1 || distance < bestDistance) {
                    bestDistance = distance;
                    best = t;
                }
            }
        }
        return best;
    }

    static void report(boolean force) {
        if (FREE) {
            // Stage 0: the free region threads' counts, read here without stopping them (each long is written by one thread only).
            ALL.searches += freeDelta(0);
            ALL.looked += freeDelta(1);
            ALL.matches += freeDelta(2);
            ALL.built += freeDelta(3);
            ALL.dropped += freeDelta(4);
            ALL.tests += freeDelta(5);
            ALL.testsSaved += freeDelta(6);
            ALL.errors += freeDelta(7);
        }
        long now = System.nanoTime();
        if (ALL.searches == reportedSearches || !force && now - lastReport < 10_000_000_000L) return;
        lastReport = now;
        reportedSearches = ALL.searches;
        RustCore.LOG.info("[ruby] crowd {} searches={} entities={} matches={} tables={}-{} checks={} unusual={} mismatches={} tests={} testsSaved={} nearestChecks={} nearestMismatches={} errors={}",
            mode, ALL.searches, ALL.looked, ALL.matches, ALL.built, ALL.dropped, checks, unusual, mismatches, ALL.tests, ALL.testsSaved, nearestChecks, nearestMismatches, ALL.errors);
        if (mode == Mode.SHADOW) RustCore.LOG.info("[ruby] crowd SHADOW {}; {}", NEAR_BUDGET, NEAREST_BUDGET);
        if (FREE && OrderedFlag.AUDIT) RustCore.LOG.info("[ruby] crowd free audit: {} searches compared, {} mismatches", FREE_AUDITS.get(), FREE_MISMATCHES.get());
    }
}
