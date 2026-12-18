package rustcore.free;

import java.util.function.Consumer;
import net.minecraft.world.entity.Entity;


/** Pool thread that runs scheduled region ticks.
 * Must belong to the server thread group so Forge does not treat it as a client thread. */
public final class RegionThread extends Thread implements Units, rustcore.region.FreeCells.Worker {
    final Scheduler scheduler;
    final Gate gate;
    final Ctx ctx;
    final int number;
    /** Region currently ticked by this thread; written only by this thread. */
    RegionData data;
    int poiTask;
    boolean poiLocal;
    FreeLevel poiLevel;
    int poiX, poiZ;
    private rustcore.region.Region cell;
    private RegionThread cellOwner;
    boolean helping;
    Gate.Lane[] scoped = new Gate.Lane[8];
    int scopedTop, scopeDepth;
    int[] scopeBase = new int[8], scopeGen = new int[8];
    Ctx[] scopeCtx = new Ctx[8];
    boolean sameThreadOnce;
    final Class<?>[] hereTasks = new Class<?>[Threads.HERE_MAX];
    int hereDepth;
    Object borrowedRandom;
    public boolean wireSignal = true;
    Snapshots snapshots;
    final Stall.Slot watch = new Stall.Slot();
    /** True if the current isolation unit acquired locks beyond its own region. */
    boolean wideUnit;

    void markWide() {
        (cellOwner != null ? cellOwner : this).wideUnit = true;
    }
    boolean inBody, endingUnit;
    Throwable isolatedThrow;
    /** Scheduler lock-guarded idle condition, idle-stack flag, and handed region. */
    final java.util.concurrent.locks.Condition idle;
    boolean idleWaiting;
    RegionData handed;
    volatile long chunkWaits, enters, stops, leafLeaks, busyNanos;
    final rustcore.free.LeafDepth leaf;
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
                // Only isolate the exact throw frozen by tickIsolated; a replacement throw from finally crashes normally.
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
            if (isolated) {
                scheduler.ended();
                return;
            }
        }
    }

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
            // Publish failure before endTick so the Server thread sees it before taking this region.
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

    /** Runs a region tick with isolation, freezing a failing region before endTick so the next window sees it. */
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
                t.addSuppressed(e);
                alone = false;
            }
            if (alone) {
                // Freeze and queue before endTick so any following window observes both.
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

    /** Runs one unit of the owned region, yielding to pending steps, enters, or stops. */
    @Override
    public void unit(Runnable body) {
        gate.beginUnit(ctx);
        poiTask = 0;
        sameThreadOnce = false;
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

    @Override
    public rustcore.region.Region cell() {
        return cell;
    }

    @Override
    public void beginCell(rustcore.region.Region c, Object host) {
        // Release any leaked LEAF lock before starting the cell so another cell cannot deadlock on POI stop.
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

    /** Releases any leaked LEAF lock after a cell entity tick to prevent wave deadlock. */
    public void afterCellEntity() {
        if (cell != null) Threads.leafRelease(this);
    }

    Ctx gateCtx() {
        return cellOwner != null ? cellOwner.ctx : ctx;
    }

    RegionData gateOwnerData() {
        return cellOwner != null ? cellOwner.data : data;
    }

    boolean inCell() {
        return cell != null;
    }

    /** Holds other cells in the wave while borrowing the region's gate context from inside a cell. */
    void borrow(Ctx c, rustcore.region.Why why) {
        rustcore.region.FreeCells.holdForFree(why);
        c.thread = this;
    }

    void giveBack(Ctx c) {
        if (cellOwner != null) c.thread = cellOwner;
    }
}
