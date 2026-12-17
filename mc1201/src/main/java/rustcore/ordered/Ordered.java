package rustcore.ordered;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import rustcore.RustCore;

/**
 * Entry points of ordered parallel. Old code calls these only behind {@code if (OrderedFlag.ON)} (or
 * {@code WorldHash.ON} for the lockstep hash), both constants. Frozen interface.
 *
 * <p>Each loop owner (a free region's RegionData, the cells remainder of a level, or the level when regions are off) has one
 * {@link Owner}: its PayModel, its loop count and, while it is crowded, its look-ahead {@link Window}. The owner's thread sets it
 * as the current one in {@link #loopStart} and clears it in {@link #loopEnd}; everything in between (before, slab, kindOn) reads
 * only this thread's state. A region that changes threads between ticks hands its Owner on through the scheduler's lock.
 */
public final class Ordered {
    private static final ThreadLocal<boolean[]> PRECOMPUTE = ThreadLocal.withInitial(() -> new boolean[1]);
    /** The owner whose loop runs on this thread now, or null. */
    private static final ThreadLocal<Owner> CURRENT = new ThreadLocal<>();
    /**
     * Owners by their key; weak, so a retired region or an unloaded level takes its Owner with it. A value must never reach its key
     * strongly (a WeakHashMap value is held strongly by the map): the cells keys hold only a name, and a window drops its chunks
     * at loop end (Window.end), so an Owner reaches no level between its loops.
     */
    private static final Map<Object, Owner> OWNERS = new WeakHashMap<>();
    /** The key of each level's cells remainder. */
    private static final Map<Object, Object> CELLS = new WeakHashMap<>();
    /** -Druby.ordered.report=<seconds> (default 30): how often each busy owner logs its PayModel line; 0 = never. */
    static final long REPORT_NANOS = Math.max(0, Long.getLong(rustcore.RubyProperties.key("ruby.ordered.report"), 30L)) * 1_000_000_000L;

    /** The state of one loop owner. */
    static final class Owner {
        final String name;
        final PayModel pay = new PayModel();
        long loops;
        /** This loop: on or a baseline tick, start time, entities ticked. */
        boolean on;
        long start;
        int ticked;
        /** Null until the first on tick; it takes memory only in a loop with enough entities, while the memory cap allows. */
        Window window;
        /** The window of this loop, or null when there is none this loop. */
        Window active;
        long lastReport = System.nanoTime();
        /** Set by {@link Ordered#inherit}, taken at the next loop start. */
        volatile Owner parent;
        /** Guarded by this Owner: inside a loop (so retire leaves the window to loopEnd), and retired. */
        boolean inLoop, retired;

        Owner(String name) {
            this.name = name;
        }
    }

    private Ordered() {}

    private static Owner owner(Object key) {
        synchronized (OWNERS) {
            Owner o = OWNERS.get(key);
            if (o == null) {
                o = new Owner(String.valueOf(key));
                OWNERS.put(key, o);
            }
            return o;
        }
    }

    /**
     * A free region was split off from {@code parent}, or {@code parent} was merged into {@code child}: the child's PayModel takes
     * the parent's backoff, so that region churn does not start every new region with a fresh probe (FreeLevel.split, merged).
     */
    public static void inherit(Object parent, Object child) {
        if (!OrderedFlag.ON) return;
        Owner from, to;
        synchronized (OWNERS) {
            from = OWNERS.get(parent);
            if (from == null) return;
            to = OWNERS.get(child);
            if (to == null) OWNERS.put(child, to = new Owner(String.valueOf(child)));
        }
        // Applied by the child's own thread at its next loop start (a PayModel belongs to its owner's thread).
        to.parent = from;
    }

    /**
     * A free region retired (merged into another, or its land ended): its window's memory and budget are given back at once, not
     * when the GC collects the key and the Owner (an old-generation RegionData may wait many minutes). Call after {@link #inherit}.
     */
    public static void retire(Object key) {
        if (!OrderedFlag.ON) return;
        Owner o;
        synchronized (OWNERS) {
            o = OWNERS.remove(key);
        }
        if (o == null) return;
        synchronized (o) {
            o.retired = true;
            if (!o.inLoop && o.window != null) o.window.retire();
        }
    }

    /** The key for the serial remainder of the cells of a level (one owner per level, not per wave). */
    public static Object cellsKey(Object level) {
        synchronized (CELLS) {
            return CELLS.computeIfAbsent(level, l -> {
                // Only the name: a key that reached its level would keep the level (and this entry) alive for ever.
                String name = "cells " + (l instanceof ServerLevel s ? s.dimension().location() : l);
                return new Object() {
                    @Override
                    public String toString() {
                        return name;
                    }
                };
            });
        }
    }

    /** Before the entity loop of a region, a cell's serial walk or the level (regions off). {@code entities} is walked in this order. */
    public static void loopStart(Object owner, Iterable<? extends Entity> entities) {
        if (!OrderedFlag.ON) return;
        Owner o = owner(owner);
        Owner parent = o.parent;
        if (parent != null) {
            o.parent = null;
            o.pay.inherit(parent.pay, parent.loops, o.loops);
        }
        // Timed from here: the window's snapshot and first batches belong to the cost of an on tick.
        o.start = System.nanoTime();
        o.on = o.pay.tickOn(o.loops);
        o.ticked = 0;
        o.active = null;
        boolean retired;
        synchronized (o) {
            o.inLoop = true;
            retired = o.retired;
        }
        // A closed scanner gate means no slab is ever used: then no snapshot, no gather, no fill (Slab.of checks the gate too).
        if (!retired && o.on && o.pay.kindOn(Kind.SLAB) && !Slab.off && Slab.open()) {
            if (o.window == null) o.window = Window.make(o);
            if (o.window != null && o.window.start(entities)) o.active = o.window;
        }
        CURRENT.set(o);
    }

    /**
     * May the free region whose loop runs on this thread give its unit back between two entities?
     * Not while the loop has a look-ahead window: its batches were computed ahead from the entities as they were, and what other threads
     * change while the region is given back is not seen by this thread's window. Without a window (a baseline tick, a small loop) the loop
     * only counts, so a yield is safe.
     */
    public static boolean yieldSafe() {
        if (!OrderedFlag.ON) return true;
        Owner o = CURRENT.get();
        return o == null || o.active == null;
    }

    /** Right before {@code e} ticks in the loop of the current thread. */
    public static void before(Entity e) {
        if (!OrderedFlag.ON) return;
        Owner o = CURRENT.get();
        if (o == null) return;
        o.ticked++;
        Window w = o.active;
        if (w != null) w.before(e);
    }

    /** After the loop: drains or cancels this owner's batches; only then may native memory be freed. */
    public static void loopEnd(Object owner) {
        if (OrderedFlag.ON) {
            Owner o = CURRENT.get();
            if (o != null) {
                CURRENT.remove();
                if (o.active != null) o.active.end();
                o.active = null;
                synchronized (o) {
                    o.inLoop = false;
                    if (o.retired && o.window != null) o.window.retire();
                }
                long took = System.nanoTime() - o.start;
                o.pay.tickEnd(o.loops, o.on, took, o.ticked);
                o.loops++;
                long now = System.nanoTime();
                if (REPORT_NANOS > 0 && now - o.lastReport > REPORT_NANOS && o.ticked >= PayModel.MIN_SAMPLE) {
                    o.lastReport = now;
                    RustCore.LOG.info("[ruby] ordered flip {}: {} entities={} window={}", o.name, o.pay.report(), o.ticked, o.window == null ? "-" : o.window.report());
                }
            }
        }
        if (WorldHash.ON && owner instanceof ServerLevel level) WorldHash.tick(level);
    }

    /** Runs a whole loop: {@code forEach} walks the entities in their order and {@code tick} ticks each (regions off, cells remainder). */
    public static void walk(Object owner, Consumer<Consumer<Entity>> forEach, Consumer<Entity> tick) {
        if (!OrderedFlag.ON) {
            forEach.accept(tick);
            loopEnd(owner);
            return;
        }
        // The snapshot is only taken when a window wants it (a crowded owner on an on tick).
        Iterable<Entity> snapshot = () -> {
            java.util.List<Entity> all = new java.util.ArrayList<>();
            forEach.accept(all::add);
            return all.iterator();
        };
        loopStart(owner, snapshot);
        try {
            forEach.accept(e -> {
                before(e);
                tick.accept(e);
            });
        } finally {
            loopEnd(owner);
        }
    }

    /** The slab of {@code e} while {@code e} ticks on this thread, or null (use the original). */
    public static Slab slab(Entity e) {
        if (!OrderedFlag.ON) return null;
        Owner o = CURRENT.get();
        Window w = o == null ? null : o.active;
        return w == null ? null : w.slab(e);
    }

    /** {@link #slab} only when the current owner's pay model allows kind SLAB now: one thread-local lookup for both tests. */
    static Slab slabIfOn(Entity e) {
        Owner o = CURRENT.get();
        if (o == null || !o.pay.kindOn(Kind.SLAB)) return null;
        Window w = o.active;
        return w == null ? null : w.slab(e);
    }

    /** Whether the kind may be used now on this thread (switch, kind flag, pay model of the current owner). */
    public static boolean kindOn(Kind k) {
        if (!OrderedFlag.ON) return false;
        Owner o = CURRENT.get();
        // Outside an owner's loop (chunk phase, the window) only the switch and the kind flag decide.
        return o == null ? OrderedFlag.kind(k) : o.pay.kindOn(k);
    }

    /** The pay model of the loop that runs on this thread now, or null; for use sites that count hits, misses and time. */
    public static PayModel pay() {
        if (!OrderedFlag.ON) return null;
        Owner o = CURRENT.get();
        return o == null ? null : o.pay;
    }

    /** True while this thread gathers inputs for precomputation; the random guard (audit) throws on a draw then. */
    public static boolean inPrecompute() {
        return PRECOMPUTE.get()[0];
    }

    /** Sets the flag for {@link #inPrecompute()}; the caller resets it in a finally block. */
    public static void precompute(boolean on) {
        PRECOMPUTE.get()[0] = on;
    }
}
