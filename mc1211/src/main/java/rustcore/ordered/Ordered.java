package rustcore.ordered;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import rustcore.RustCore;

/**
 * Entry points of ordered parallel. Old code calls these only behind {@code if (OrderedFlag.ON)} (or
 * {@code WorldHash.ON} for the lockstep hash), both constants. Frozen interface. Owner: part C.
 *
 * <p>Each loop owner (a free region's RegionData, the cells remainder of a level, or the level when regions are off) has one
 * {@link Owner}: its PayModel, its loop count and, while it is crowded, its look-ahead {@link Window}. The owner's thread sets it
 * as the current one in {@link #loopStart} and clears it in {@link #loopEnd}; everything in between (before, slab, kindOn) reads
 * only this thread's state. A region that changes threads between ticks hands its Owner on through the scheduler's lock.
 */
public final class Ordered {
    private static final ThreadLocal<boolean[]> PRECOMPUTE = ThreadLocal.withInitial(() -> new boolean[1]);
    private static final ThreadLocal<Owner> CURRENT = new ThreadLocal<>();
    /** Weak map of loop owners; values must never hold strong references to their keys between loops. */
    private static final Map<Object, Owner> OWNERS = new WeakHashMap<>();
    private static final Map<Object, Object> CELLS = new WeakHashMap<>();
    static final long REPORT_NANOS = Math.max(0, Long.getLong(rustcore.RubyProperties.key("ruby.ordered.report"), 30L)) * 1_000_000_000L;

    static final class Owner {
        final String name;
        final PayModel pay = new PayModel();
        long loops;
        boolean on;
        long start;
        int ticked;
        Window window;
        Window active;
        long lastReport = System.nanoTime();
        volatile Owner parent;
        /** Guarded by this Owner: tracks active loop and retirement so retire() defers to loopEnd() if running. */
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

    /** Passes parent PayModel backoff to a split/merged child; applied on the child's thread at its next loopStart. */
    public static void inherit(Object parent, Object child) {
        if (!OrderedFlag.ON) return;
        Owner from, to;
        synchronized (OWNERS) {
            from = OWNERS.get(parent);
            if (from == null) return;
            to = OWNERS.get(child);
            if (to == null) OWNERS.put(child, to = new Owner(String.valueOf(child)));
        }
        to.parent = from;
    }

    /** Immediately releases a retired region's window memory and budget; call after {@link #inherit}. */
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

    public static Object cellsKey(Object level) {
        synchronized (CELLS) {
            return CELLS.computeIfAbsent(level, l -> {
                // Only the name: a key that reached its level would keep the level (and this entry) alive for ever.
                String name = "cells " + (l instanceof ServerLevel s ? s.dimension().identifier() : l);
                return new Object() {
                    @Override
                    public String toString() {
                        return name;
                    }
                };
            });
        }
    }

    /** Begins an ordered entity loop and starts its look-ahead window when enabled. */
    public static void loopStart(Object owner, Iterable<? extends Entity> entities) {
        if (!OrderedFlag.ON) return;
        Owner o = owner(owner);
        Owner parent = o.parent;
        if (parent != null) {
            o.parent = null;
            o.pay.inherit(parent.pay, parent.loops, o.loops);
        }
        o.start = System.nanoTime();
        o.on = o.pay.tickOn(o.loops);
        o.ticked = 0;
        o.active = null;
        boolean retired;
        synchronized (o) {
            o.inLoop = true;
            retired = o.retired;
        }
        if (!retired && o.on && o.pay.kindOn(Kind.SLAB) && !Slab.off && Slab.open()) {
            if (o.window == null) o.window = Window.make(o);
            if (o.window != null && o.window.start(entities)) o.active = o.window;
        }
        CURRENT.set(o);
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

    /** Ends the loop and drains or cancels active batches so native memory can be reclaimed. */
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

    public static void walk(Object owner, Consumer<Consumer<Entity>> forEach, Consumer<Entity> tick) {
        if (!OrderedFlag.ON) {
            forEach.accept(tick);
            loopEnd(owner);
            return;
        }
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

    public static Slab slab(Entity e) {
        if (!OrderedFlag.ON) return null;
        Owner o = CURRENT.get();
        Window w = o == null ? null : o.active;
        return w == null ? null : w.slab(e);
    }

    static Slab slabIfOn(Entity e) {
        Owner o = CURRENT.get();
        if (o == null || !o.pay.kindOn(Kind.SLAB)) return null;
        Window w = o.active;
        return w == null ? null : w.slab(e);
    }

    public static boolean kindOn(Kind k) {
        if (!OrderedFlag.ON) return false;
        Owner o = CURRENT.get();
        return o == null ? OrderedFlag.kind(k) : o.pay.kindOn(k);
    }

    public static PayModel pay() {
        if (!OrderedFlag.ON) return null;
        Owner o = CURRENT.get();
        return o == null ? null : o.pay;
    }

    /** True while gathering precompute inputs; audit random guards throw if RNG is drawn during this window. */
    public static boolean inPrecompute() {
        return PRECOMPUTE.get()[0];
    }

    public static void precompute(boolean on) {
        PRECOMPUTE.get()[0] = on;
    }
}
