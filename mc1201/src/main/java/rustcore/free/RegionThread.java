package rustcore.free;

import java.util.function.Consumer;
import net.minecraft.world.entity.Entity;


/** Pool worker thread in free mode that runs region ticks and helps with cell waves.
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
    /** Per-thread idle condition and handoff slot, guarded by the scheduler lock. */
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
            long waited0 = Scheduler.BEHIND_EXCUSE ? waited() : 0;
            long held0 = ctx.windowHeldNs;
            if (RegionReport.ON) waitsBefore();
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
                if (RegionReport.ON && ran) waitsAfter(d);
                scheduler.done(this, d, start, end, ran, Scheduler.BEHIND_EXCUSE && ran ? waited() - waited0 : 0, ran ? ctx.windowHeldNs - held0 : 0);
            }
            // Isolated thread exits; the next window spawns a replacement.
            if (isolated) {
                scheduler.ended();
                return;
            }
        }
    }

    private long waited() {
        long s = 0;
        for (long w : ctx.waitNs) s += w;
        return s;
    }

    private final long[] waitsAt = RegionReport.ON ? new long[RegionReport.WAITS] : null;

    private void waitsBefore() {
        int k = ctx.waitNs.length;
        System.arraycopy(ctx.waitNs, 0, waitsAt, 0, k);
        System.arraycopy(ctx.ownWhyNs, 0, waitsAt, k, ctx.ownWhyNs.length);
    }

    private void waitsAfter(RegionData d) {
        int k = ctx.waitNs.length;
        for (int i = 0; i < k; i++) d.repWait[i] += ctx.waitNs[i] - waitsAt[i];
        for (int i = 0; i < ctx.ownWhyNs.length; i++) d.repWait[k + i] += ctx.ownWhyNs[i] - waitsAt[k + i];
    }

    private Throwable failedEarly;

    private boolean tick(RegionData d) {
        FreeLevel fl = d.fl;
        Consumer<Entity> entityTick = fl.windowTick;
        if (!gate.beginTick(ctx, d.region)) return false;
        d.tickBegan = System.nanoTime();
        data = d;
        if (!fl.synchronizedTicks()) d.serial = RegionData.SERIALS.incrementAndGet();
        try {
            RegionTick.run(fl, d, entityTick, fl.windowEntities && entityTick != null, this);
        } catch (Throwable t) {
            // Block window STOP until endTick and wait out any STOP granted before the throw.
            gate.failing(ctx);
            if (RuntimeDetect.ON) RuntimeDetect.onRegionException(t, d);
            // Publish failure before endTick so the Server thread sees it before taking this region.
            failedEarly = t;
            scheduler.global.fail(t, d);
            throw t;
        } finally {
            data = null;
            borrowedRandom = null;
            d.tickBegan = 0;
            gate.endTick(ctx);
        }
        return true;
    }

    /** Runs a region tick with isolation, freezing a failing region before endTick so the next window sees it. */
    private boolean tickIsolated(RegionData d) {
        FreeLevel fl = d.fl;
        Consumer<Entity> entityTick = fl.windowTick;
        if (!gate.beginTick(ctx, d.region)) return false;
        d.tickBegan = System.nanoTime();
        data = d;
        if (!fl.synchronizedTicks()) d.serial = RegionData.SERIALS.incrementAndGet();
        wideUnit = inBody = endingUnit = false;
        isolatedThrow = null;
        try {
            RegionTick.run(fl, d, entityTick, fl.windowEntities && entityTick != null, this);
        } catch (Throwable t) {
            gate.failing(ctx);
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
            d.tickBegan = 0;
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
        boolean ok = false;
        try {
            body.run();
            ok = true;
            if (Isolate.ON) inBody = false;
        } finally {
            if (Isolate.ON) {
                if (ctx.held.size() > 1 || Threads.leafHeld()) wideUnit = true;
                endingUnit = true;
            }
            borrowedRandom = null;
            Threads.leafRelease(this);
            // Mark the region failing on release so no window STOP is granted before the tick catch publishes the failure.
            if (ok) gate.endUnit(ctx);
            else gate.endUnitFailed(ctx);
            if (Isolate.ON) endingUnit = false;
        }
    }

    static final boolean YIELD = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.yield"), "on").trim());

    /** Yields between tick items when safe; callers must revalidate state after a yield.
     * Refuses to yield inside cells, scoped lanes, LEAF locks, wide isolation units, or ordered windows. */
    boolean yieldItem(RegionData d, int causes) {
        int why = d.region.wanted;
        // Skip yielding for a deferred step while the Server thread is busy with chunks.
        if ((why & Gate.WANT_STEP) != 0 && gate.stepsDeferred()) return false;
        if (cell != null || cellOwner != null || scopeDepth != 0 || scopedTop != 0) return false;
        if (Isolate.ON && wideUnit) return false;
        if (!Gate.mayYield(ctx)) return false;
        if (Threads.leafHeldAny()) return false;
        if (rustcore.ordered.OrderedFlag.ON && !rustcore.ordered.Ordered.yieldSafe()) return false;
        long t0 = System.nanoTime();
        if (!gate.yieldUnit(ctx, causes)) return false;
        poiTask = 0;
        sameThreadOnce = false;
        hereDepth = 0;
        borrowedRandom = null;
        if (RegionReport.ON) RegionReport.yielded(d, why, System.nanoTime() - t0);
        return true;
    }

    /** Acquires another region until the unit ends; Land only changes in windows. */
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
        // Release any leaked LEAF lock before starting a cell so another cell taking the POI stop cannot deadlock.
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

    @Override
    public void waveEnd() {
        Runnable y = waveYield;
        if (y != null) y.run();
    }

    Runnable waveYield;

    /** Releases any LEAF lock leaked by a caught exception inside a cell entity tick to prevent wave deadlocks. */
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
