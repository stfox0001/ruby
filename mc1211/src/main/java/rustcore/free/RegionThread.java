package rustcore.free;

import java.util.function.Consumer;
import net.minecraft.world.entity.Entity;


/**
 * A pool thread of part 1e (plan section 2). It takes the region the scheduler gives it, runs one region tick and gives the region back;
 * a region keeps its data when it changes threads. In the thread group of the server, or Forge would take it for a client thread.
 */
public final class RegionThread extends Thread implements Units, rustcore.region.FreeCells.Worker {
    final Scheduler scheduler;
    final Gate gate;
    final Ctx ctx;
    final int number;
    /** The region whose tick runs on this thread now (RegionData.current()); only this thread writes it. */
    RegionData data;
    /** Depth of ServerLevel.onBlockStateChange on this thread, and whether its position is on the own region (Threads.poiBegin). */
    int poiTask;
    boolean poiLocal;
    FreeLevel poiLevel;
    int poiX, poiZ;
    /** -Druby.cells=on (rustcore.region.FreeCells): the cell this thread runs now, and for a helper the thread whose region it is. */
    private rustcore.region.Region cell;
    private RegionThread cellOwner;
    /** Set by the scheduler: no region tick is due, help an open wave of cells instead. */
    boolean helping;
    /** defaults-perf: lanes taken by ModLanes.scope, and per open scope where its lanes start, Ctx.releaseGen then and the context. */
    Gate.Lane[] scoped = new Gate.Lane[8];
    int scopedTop, scopeDepth;
    int[] scopeBase = new int[8], scopeGen = new int[8];
    Ctx[] scopeCtx = new Ctx[8];
    /** C2ME1: the next isSameThread asked on this thread answers true once (Threads.sameThreadOnce). */
    boolean sameThreadOnce;
    /** Server tasks this thread runs in place right now (Threads.taskIn), innermost last: their classes, and how deep. */
    final Class<?>[] hereTasks = new Class<?>[Threads.HERE_MAX];
    int hereDepth;
    /** C2ME2: the level random RegionRandom lent this thread in this unit (only when C2ME checks it; Threads.borrowsRandom). */
    Object borrowedRandom;
    /** RedStoneWireBlock.shouldSignal of this thread (R1, rustcore.mixin.free.WireSignalMixin); only this thread uses it. */
    public boolean wireSignal = true;
    /** Forge block snapshot capture of this thread, one per level (R8, Snapshots); only this thread uses it. */
    Snapshots snapshots;
    /** WATCHDOG: when the region tick of this thread began, for RegionWatchdog. */
    final Stall.Slot watch = new Stall.Slot();
    /**
     * ISOLATE: the unit running now (or the last one) took more than its own region: an entered region, VOID, the STOP (also one taken
     * for a single server task and given back before the unit ends), a lane or the LEAF lock. Set when it is taken (Threads.stopAll,
     * stopAllForTask, leafLock, enter) and when the unit ends holding it; cleared when a unit begins.
     */
    boolean wideUnit;

    /** ISOLATE: the unit took more than its region. Inside a cell the mark goes to the thread of the region the cell belongs to. */
    void markWide() {
        (cellOwner != null ? cellOwner : this).wideUnit = true;
    }
    /** ISOLATE: a unit body has begun and not returned (a throw out of it is the unit's), and its end (leafRelease, endUnit) has not begun. */
    boolean inBody, endingUnit;
    /** ISOLATE: the throw for which tickIsolated froze its region and queued it (Isolate.failed); any other throw is a normal crash. */
    Throwable isolatedThrow;
    /** A1 (Scheduler.LEADER): this thread's own idle wait, on the scheduler's lock; under that lock: on the idle stack now, and (A2) the region claimed for it. */
    final java.util.concurrent.locks.Condition idle;
    boolean idleWaiting;
    RegionData handed;
    // Counters of this thread, read by the report.
    volatile long chunkWaits, enters, stops, leafLeaks, busyNanos;
    /** A6: the LEAF holds of this thread, counted (Threads.LEAF_DEPTH); only this thread uses it. */
    final rustcore.free.LeafDepth leaf;
    /** A5b: the last chunk holders Threads.chunk / chunkNow looked up on this thread (HolderCache); only this thread uses it. */
    final HolderCache holders = new HolderCache();

    RegionThread(Scheduler scheduler, int number) {
        super(rustcore.Platform.get().serverThreadGroup(), "Server region thread " + number);
        this.scheduler = scheduler;
        this.gate = scheduler.gate;
        this.number = number;
        idle = scheduler.newCondition();
        ctx = new Ctx(getName(), false);
        ctx.thread = this;
        leaf = Threads.newLeafDepth(this);
        setDaemon(true);
        setContextClassLoader(Thread.currentThread().getContextClassLoader());
    }

    @Override
    public void run() {
        while (true) {
            RegionData d = scheduler.take(this);
            if (d == null) {
                if (!helping) break;
                helping = false;
                long start = System.nanoTime();
                try {
                    if (rustcore.region.FreeCells.help(this)) busyNanos += System.nanoTime() - start;
                } catch (Throwable t) {
                    if (RuntimeDetect.ON) RuntimeDetect.onRegionException(t, data);
                    scheduler.global.fail(t, null);
                } finally {
                    Threads.leafRelease(this);
                }
                continue;
            }
            long start = System.nanoTime();
            if (RegionWatchdog.ON) watch.begin(d, start);
            boolean ran = false, isolated = false;
            try {
                ran = Isolate.ON ? tickIsolated(d) : tick(d);
            } catch (Throwable t) {
                // ISOLATE: frozen now only if tickIsolated froze it for this throw (a frozen region never begins a tick again).
                // A throw that replaced it (endTick in tickIsolated's finally) is not isolated: the server crashes with it, as without isolation.
                if (Isolate.ON && t == isolatedThrow) {
                    isolated = true;
                } else if (t != failedEarly) {
                    scheduler.global.fail(t, d);
                }
                failedEarly = null;
            } finally {
                long end = System.nanoTime();
                if (RegionWatchdog.ON) watch.end();
                if (ran) busyNanos += end - start;
                if (HolderCache.CLEAR) holders.clear();
                scheduler.done(this, d, start, end, ran);
            }
            // ISOLATE: this thread ends; the next window starts a fresh one in its place (Scheduler.replace).
            if (isolated) {
                scheduler.ended();
                return;
            }
        }
    }

    /** a throw of {@link #tick} already handed to Global.fail before its endTick. */
    private Throwable failedEarly;

    private boolean tick(RegionData d) {
        FreeLevel fl = d.fl;
        Consumer<Entity> entityTick = fl.windowTick;
        if (!gate.beginTick(ctx, d.region)) return false;
        data = d;
        if (!fl.synchronizedTicks()) d.serial = RegionData.SERIALS.incrementAndGet();
        try {
            RegionTick.run(fl, d, entityTick, fl.windowEntities && entityTick != null, this);
        } catch (Throwable t) {
            if (RuntimeDetect.ON) RuntimeDetect.onRegionException(t, d);
            // published before endTick, so the Server thread sees the failure before it can take this region for a window.
            failedEarly = t;
            scheduler.global.fail(t, d);
            throw t;
        } finally {
            data = null;
            borrowedRandom = null;
            gate.endTick(ctx);
        }
        return true;
    }

    /**
     * ISOLATE (-Druby.isolate=on): tick with the same frames (run, this, RegionTick.run) and the throw caught one frame further in,
     * before endTick: once the tick ends the window may open, and by then a region that is to stop alone must be frozen.
     */
    private boolean tickIsolated(RegionData d) {
        FreeLevel fl = d.fl;
        Consumer<Entity> entityTick = fl.windowTick;
        if (!gate.beginTick(ctx, d.region)) return false;
        data = d;
        if (!fl.synchronizedTicks()) d.serial = RegionData.SERIALS.incrementAndGet();
        wideUnit = inBody = endingUnit = false;
        isolatedThrow = null;
        try {
            RegionTick.run(fl, d, entityTick, fl.windowEntities && entityTick != null, this);
        } catch (Throwable t) {
            if (RuntimeDetect.ON) RuntimeDetect.onRegionException(t, d);
            boolean alone;
            try {
                alone = Isolate.mayIsolate(t, this, d);
            } catch (Throwable e) {
                // The check itself broke: the original throw crashes the server, with this one attached.
                t.addSuppressed(e);
                alone = false;
            }
            if (alone) {
                // Frozen and queued before endTick: the window that may open right after this tick finds both (crash report first).
                d.region.freeze();
                isolatedThrow = t;
                Isolate.failed(d, t, this);
            }
            throw t;
        } finally {
            data = null;
            borrowedRandom = null;
            gate.endTick(ctx);
        }
        return true;
    }

    /** One unit of the own region; waits while a step, an ENTER or a STOP wants the region first. */
    @Override
    public void unit(Runnable body) {
        gate.beginUnit(ctx);
        poiTask = 0; // a throw out of onBlockStateChange in an earlier unit left it counted
        sameThreadOnce = false; // C2ME1: a throw between arming and C2ME's check left it set
        hereDepth = 0;
        borrowedRandom = null;
        if (Isolate.ON) {
            wideUnit = false;
            inBody = true;
        }
        try {
            body.run();
            if (Isolate.ON) inBody = false;
        } finally {
            if (Isolate.ON) {
                if (ctx.held.size() > 1 || Threads.leafHeld()) wideUnit = true;
                endingUnit = true;
            }
            borrowedRandom = null;
            Threads.leafRelease(this);
            gate.endUnit(ctx);
            if (Isolate.ON) endingUnit = false;
        }
    }

    /** Holds another region until the unit ends. Land does not change while this thread is inside a tick (only in the window). */
    void enter(Region r) {
        Ctx c = gateCtx();
        if (!c.inUnit) throw new IllegalStateException(getName() + " enters " + r + " outside a unit");
        enters++;
        if (Isolate.ON) markWide();
        if (cell == null) {
            gate.enter(c, r);
            return;
        }
        borrow(c, rustcore.region.Why.FREE);
        try {
            gate.enter(c, r);
        } finally {
            giveBack(c);
        }
    }

    // Cells (rustcore.region.FreeCells).

    @Override
    public rustcore.region.Region cell() {
        return cell;
    }

    @Override
    public void beginCell(rustcore.region.Region c, Object host) {
        // C3: a LEAF lock this thread still holds (left by an exception, for example while the host ticked the players before the first
        // wave) is given back before the cell starts: another cell that takes the POI stop would block on it forever.
        Threads.leafRelease(this);
        poiTask = 0;
        cell = c;
        if (host != this) {
            cellOwner = (RegionThread) host;
            data = cellOwner.data;
        }
    }

    @Override
    public void endCell() {
        cell = null;
        poiTask = 0;
        // A LEAF lock left by an exception in the cell is given back here, on helpers and on the region's own thread (C3).
        Threads.leafRelease(this);
        if (cellOwner != null) {
            cellOwner = null;
            data = null;
            borrowedRandom = null;
        }
    }

    @Override
    public boolean regionDue() {
        return scheduler.regionDue();
    }

    /**
     * C3: after every entity of a cell (Region.tickOne), before its stop is given back. A LEAF lock left by an exception that was caught
     * inside the entity tick would otherwise stay with this thread for the rest of the cell, and another cell that takes the POI stop
     * would then block on it while this thread waits for that stop: the wave, and then the server, would hang.
     */
    public void afterCellEntity() {
        if (cell != null) Threads.leafRelease(this);
    }

    /** The gate context of the region this thread works for: its own, or for a helper in a cell the one of the region's own thread. */
    Ctx gateCtx() {
        return cellOwner != null ? cellOwner.ctx : ctx;
    }

    /** The region data of the region this thread works for (in a cell: the region the cell belongs to). */
    RegionData gateOwnerData() {
        return cellOwner != null ? cellOwner.data : data;
    }

    /** True while this thread runs a cell. */
    boolean inCell() {
        return cell != null;
    }

    /**
     * Before a call of the free gate from inside a cell: the other cells of the wave stand still until this entity is done (so only this
     * thread uses the region's context now), and the context wakes this thread while it waits.
     */
    void borrow(Ctx c, rustcore.region.Why why) {
        rustcore.region.FreeCells.holdForFree(why);
        c.thread = this;
    }

    void giveBack(Ctx c) {
        if (cellOwner != null) c.thread = cellOwner;
    }
}
