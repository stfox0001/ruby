package rustcore.free;

import com.mojang.datafixers.util.Either;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import rustcore.mixin.free.ChunkMapAccess;

/**
 * What the hooks of part 1e do on a pool thread (plan sections 3, 4 and 6). On every other thread these methods do nothing, so the
 * hooks keep the original behaviour there.
 */
public final class Threads {
    /**
     * LEAF lock (plan section 3, lock order 4) around the POI storage maps: inside it no event, chunk access, callback or other wait.
     * A read/write lock: calls that only read POI data (decided at their entry, see leafRead) share the read lock; every other call takes
     * the write lock, which excludes all readers and writers as the single lock did before. A read lock is never upgraded; a thread that
     * holds the write lock takes it again for a nested read, so everything nested inside a writer stays exclusive.
     */
    private static final ReentrantReadWriteLock LEAF = new ReentrantReadWriteLock();
    private static final ReentrantReadWriteLock.ReadLock LEAF_READ = LEAF.readLock();
    private static final ReentrantReadWriteLock.WriteLock LEAF_WRITE = LEAF.writeLock();
    /** Times a thread that held only the read lock asked for the write lock (not expected; see writeLock). */
    private static final java.util.concurrent.atomic.AtomicLong LEAF_UPGRADES = new java.util.concurrent.atomic.AtomicLong();
    /** Times PoiManager.sectionsToVillage returned without holding LEAF although it took it at its start (checked, not expected). */
    private static final java.util.concurrent.atomic.AtomicLong LEAF_LOST = new java.util.concurrent.atomic.AtomicLong();
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    /**
     * A6: -Druby.free.leafDepth=off takes the lock again for every nested LEAF call on a region thread, as before. On (the default)
     * a region thread counts its holds in its LeafDepth (core) and takes the lock only for the outer one; see LeafDepth for why every wait
     * and exclusion stays the same. Every other thread (the Server thread) keeps the code below.
     */
    static final boolean LEAF_DEPTH = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.leafDepth"), "on").trim());

    /** The LEAF holds of a new region thread t, with the old code's side effects around the lock. */
    static LeafDepth newLeafDepth(RegionThread t) {
        return new LeafDepth(LEAF, new LeafDepth.Hooks() {
            @Override
            public void beforeOuter() {
                cellHold(rustcore.region.Why.POI);
            }

            @Override
            public void wrote() {
                if (Isolate.ON) t.markWide();
            }

            @Override
            public void upgrade() {
                if (LEAF_UPGRADES.getAndIncrement() == 0) LOG.warn("[free] LEAF: a POI change inside a POI read; the read lock is given back for it", new IllegalStateException("LEAF read -> write"));
            }
        });
    }

    private Threads() {}

    public static RegionThread regionThread() {
        return Thread.currentThread() instanceof RegionThread t && t.data != null ? t : null;
    }

    /**
     * C2ME1: C2ME (fixes-general-threading-issues, asynccatchers.MixinThreadedAnvilChunkStorage) throws "Async entity load/unload" at
     * the head of ChunkMap.addEntity / removeEntity when ChunkMap.mainThreadExecutor.isSameThread() is false. In free mode region code
     * adds and removes entities on region threads (an item dropped, a block falling), which the tracker map supports (SafeMaps), so the
     * assertion is wrong there: ServerChunkCache arms this right before it calls ChunkMap (C2meEntityMixin), C2ME's check is the next
     * isSameThread on the thread and gets true once (SameThreadOnceMixin), and the arm is cleared after the call. Only when C2ME's check is
     * merged into ChunkMap; without it nothing is armed.
     */
    public static void armSameThreadOnce() {
        if (!C2meCheck.ON) return;
        RegionThread t = regionThread();
        if (t != null) t.sameThreadOnce = true;
        // check4-c2me (work 10): the thread of start-up check 4 stands in for a region thread, so C2ME's check treats it the same way
        // (before, the second run, with free regions installed, failed with "Async entity load" where a region thread passes).
        else if (Probe.isProbe(Thread.currentThread())) Probe.sameThreadOnce = true;
    }

    public static void clearSameThreadOnce() {
        if (Thread.currentThread() instanceof RegionThread t) t.sameThreadOnce = false;
        else if (Probe.isProbe(Thread.currentThread())) Probe.sameThreadOnce = false;
    }

    /**
     * True once after armSameThreadOnce, on that thread, and only when isSameThread was called by C2ME's merged check itself (its
     * handler's name ends in preventAsyncEntityLoad / preventAsyncEntityUnload). isSameThread is also what BlockableEventLoop.execute and
     * submit use to run a task inline, so any other caller gets the real answer and the arm stays for C2ME's call. The stack is looked
     * at only while armed: once per entity added or removed on a region thread with C2ME.
     */
    public static boolean sameThreadOnce() {
        Thread c = Thread.currentThread();
        if (c instanceof RegionThread t) {
            if (!t.sameThreadOnce || !calledByC2meCheck()) return false;
            t.sameThreadOnce = false;
            return true;
        }
        if (!Probe.sameThreadOnce || !Probe.isProbe(c) || !calledByC2meCheck()) return false;
        Probe.sameThreadOnce = false;
        Probe.c2mePassed++;
        return true;
    }

    /** The caller of isSameThread: frames are this method, sameThreadOnce, the mixin handler in BlockableEventLoop, isSameThread, caller. */
    private static boolean calledByC2meCheck() {
        StackWalker.StackFrame f = StackWalker.getInstance().walk(s -> s.skip(4).findFirst()).orElse(null);
        if (f != null && f.getMethodName().contains("preventAsyncEntity") && f.getClassName().equals(C2meCheck.CHUNK_MAP)) return true;
        if (!c2meMissLogged) {
            c2meMissLogged = true;
            LOG.warn("[free] C2ME1: isSameThread asked while armed by {} instead of C2ME's check; it gets the real answer (logged once)",
                    f == null ? null : f.getClassName() + "." + f.getMethodName());
        }
        return false;
    }

    private static volatile boolean c2meMissLogged;

    /** C2ME2: r is the level random RegionRandom lent the current region thread for this unit (C2meRandomMixin). */
    public static boolean borrowsRandom(Object r) {
        return Thread.currentThread() instanceof RegionThread t && t.borrowedRandom == r;
    }

    private static final class C2meCheck {
        static final String CHUNK_MAP = net.minecraft.server.level.ChunkMap.class.getName();
        static final boolean ON = find();

        /** getDeclaredMethods resolves every signature merged into ChunkMap; if one names a missing class, arm anyway (the stack check still decides). */
        private static boolean find() {
            try {
                return java.util.Arrays.stream(net.minecraft.server.level.ChunkMap.class.getDeclaredMethods())
                        .anyMatch(m -> m.getName().contains("preventAsyncEntity"));
            } catch (Throwable e) {
                LOG.warn("[free] C2ME1: cannot list ChunkMap's methods ({}); the one-shot answer stays armed, gated by the caller check", e.toString());
                return true;
            }
        }
    }

    /** G1 (rustcore.mixin.free.optimod.GcaAutoFishMixin): GCA's planned actions are added under the list's lock. */
    public static final boolean GCA_AUTO_FISH = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.gcaAutoFish", false));

    private static final boolean CARPET_PROFILER = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.carpetProfiler", false));

    /**
     * K4 (rustcore.mixin.free.optimod.CarpetProfilerMixin): Carpet's profiler does nothing on this thread, a region pool thread. Every
     * other thread (the Server thread, the client Render thread of single player for ClientLevel) runs Carpet's code as without rustcore.
     */
    public static boolean carpetProfilerOff() {
        return CARPET_PROFILER && Thread.currentThread() instanceof RegionThread;
    }

    public static boolean onRegionThread() {
        return regionThread() != null;
    }

    /** Before a pool thread changes data of another region: it holds that region until its unit ends (ENTER, plan section 3). */
    static void touch(RegionData target) {
        if (!(Thread.currentThread() instanceof RegionThread t)) return;
        RegionData own = t.data;
        if (own == null || target == null) return;
        // Callers change lists of the region (ticks, block events, tickers, entity lists): inside a cell the other cells stand still first.
        if (t.inCell()) rustcore.region.FreeCells.holdForFree(own == target ? rustcore.region.Why.LIST : rustcore.region.Why.FREE);
        if (own == target) return;
        t.enter(target.region);
    }

    /**
     * Before a pool thread changes an entity that another region owns: it enters the owner region. The owner is read again after
     * entering, because it may have handed the entity on to another region meanwhile.
     */
    public static void touchOwner(FreeEntity e) {
        if (!(Thread.currentThread() instanceof RegionThread t) || t.data == null) return;
        for (RegionData d = e.rustcore$zone(), seen = null; d != null && d != seen; d = e.rustcore$zone()) {
            touch(d);
            seen = d;
        }
    }

    /**
     * touchOwner for Entity.setPosRaw: inside a cell an entity of the own region needs nothing here. Its owner cannot change while the
     * region is held, and the prototype hook (Phase.move) already stops the other cells when it moves onto another cell's land; the LIST
     * hold of touch(own) would make every walking mob stop the whole wave. With cells off touch(own) does nothing anyway.
     */
    public static void touchOwnerMove(FreeEntity e) {
        if (Thread.currentThread() instanceof RegionThread t && t.inCell() && e.rustcore$zone() == t.data) return;
        touchOwner(e);
    }

    /** By position, for hooks outside this package. */
    public static void touch(Object level, int blockX, int blockZ) {
        if (!(Thread.currentThread() instanceof RegionThread t) || t.data == null) return;
        FreeLevel fl = FreeLevel.of(level);
        if (fl == null) return;
        RegionData target = fl.zoneAt(blockX, blockZ);
        if (target != t.data) t.enter(target.region);
    }

    /**
     * -Druby.free.savedDataLane=false brings back the old rule, a STOP for every read of saved data
     * from a region thread.
     */
    public static final boolean SAVED_DATA_LANE = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.savedDataLane")));
    /**
     * Item 23: -Druby.free.savedDataShort (default true). A region thread holds a saved data lane only until the end of the entity,
     * block entity or scheduled tick that read the data ({@link #itemEnd}), no longer until its unit ends. On DeceasedCraft cable_facades
     * (read in block shape queries, millions of times per 10 s) and puffish_skills (one file for every dimension) held their lanes for
     * whole entity units, so the regions that read them ran one after another (322 s of lane waits in 180 s). false: held to the unit's end.
     */
    public static final boolean SAVED_DATA_SHORT = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.savedDataShort")));

    /**
     * Item 23: called by the region tick after each entity, block entity and scheduled block or fluid tick. Gives back the short lanes
     * the thread holds when another region waits for one and the slice (-Druby.free.savedDataSliceUs, default 1000) is used up. What a mod keeps in a local of that one tick ends with it; a reference kept in a field was never covered
     * (the lane is taken by DimensionDataStorage.get), as before.
     */
    private static final boolean CREATE_RAILWAY_SHORT = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.createRailwayShort")));
    public static final boolean ITEM_END = SAVED_DATA_SHORT || ModLanes.SHORT || CREATE_RAILWAY_SHORT;

    public static void itemEnd() {
        if (!(Thread.currentThread() instanceof RegionThread t)) return;
        Ctx c = t.gateCtx();
        if (Gate.shortDue(c, SAVED_DATA_SLICE_NS)) t.gate.releaseShort(c);
    }

    /** Item 23: how long a region keeps a saved data lane that another region waits for before it hands it over at an entity's end. */
    static final long SAVED_DATA_SLICE_NS = Long.getLong(rustcore.RubyProperties.key("ruby.free.savedDataSliceUs"), 1000L) * 1000L;

    /** -Druby.free.safeSavedData=false disables the lane bypass for thread-safe mod SavedData (cable_facades, puffish_skills, adastra_planet_data). */
    public static final boolean SAFE_SAVED_DATA = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.safeSavedData")));
    public static volatile boolean cableFacadesLevelMapSafe, puffishSkillsSafe, adAstraPlanetSafe;

    /** True when this cached SavedData is backed by thread-safe concurrent maps and needs no Gate.Lane on cache hits. */
    public static boolean savedDataFree(String name) {
        if (!SAFE_SAVED_DATA) return false;
        if ("cable_facades_saved_data".equals(name)) return cableFacadesLevelMapSafe;
        if ("puffish_skills".equals(name)) return puffishSkillsSafe;
        // Ad Astra PlanetHandler: planetData made a ConcurrentHashMap by AdAstraPlanetMapMixin (false when that mixin did not apply).
        if ("adastra_planet_data".equals(name)) return adAstraPlanetSafe;
        return false;
    }
    /** Item 12: saved data reads from region threads that took a lane instead of a STOP, and Server thread reads outside the window while a region held that lane. */
    public static final java.util.concurrent.atomic.AtomicLong savedDataLanes = new java.util.concurrent.atomic.AtomicLong(), savedDataServerOverlaps = new java.util.concurrent.atomic.AtomicLong();

    /**
     * Item 12: a read of saved data that is already in DimensionDataStorage's cache (a hit: the map is not changed). The region thread
     * holds the lane of that one file of that one storage until its unit ends, so two regions never use the same saved data object at
     * once, as with the STOP; but regions that do not use it, and the Server thread's chunk steps, go on. A miss (the file is loaded
     * and put into the map) and a write (set) still take the STOP. Before, every read took the STOP: Ad Astra reads its planet data
     * (gravity, oxygen, temperature) on every living entity's move, so the whole entity phase of every region ran under the STOP, all
     * other regions stood still for it, and the STOP waited for every chunk step of the Server thread too.
     * <p>On the Server thread nothing changes (it takes nothing); outside the window it only counts when a region holds the lane meanwhile.
     */
    public static void savedDataHit(Gate.Lane lane) {
        RegionThread t = regionThread();
        if (t == null) {
            Global g = Global.current();
            if (g == null || Thread.currentThread() != g.thread || g.windowOpen || !SAVED_DATA_LANE) return;
            // In a chunk step: wait until no running region uses this saved data, serving other steps meanwhile, and hold its lane
            // until the step ends (Gate.serverLane). Elsewhere outside the window only counted.
            if (!g.gate.serverLane(lane, laneServe(g, lane)) && g.gate.laneHeld(lane) && savedDataServerOverlaps.incrementAndGet() == 1)
                LOG.info("[free] item 12: first Server thread read of saved data outside a step while a region held its lane ({})", lane,
                    new Throwable("where (not an error)"));
            return;
        }
        Ctx c = t.gateCtx();
        if (!c.inUnit) return;
        if (!SAVED_DATA_LANE || t.inCell()) {
            stopAll("saved data");
            return;
        }
        if (c.held.contains(t.gate.stopRes())) {
            t.gate.pinStop(c); // the unit holds the STOP already; keep it to the unit's end
            return;
        }
        savedDataLanes.incrementAndGet();
        if (Isolate.ON) t.markWide();
        t.gate.lane(c, lane);
    }

    /** how long the Server thread may wait for a saved data lane in a chunk step before the server ends with a report. */
    static final long LANE_LIMIT_NS = Long.getLong(rustcore.RubyProperties.key("ruby.free.serverLaneLimitMs"), 60_000L) * 1_000_000L;

    /**
     * what the Server thread does while it waits for a saved data lane (Gate.serverLane): it serves other steps as before,
     * keeps the original watchdog from taking the wait for a hung tick, and after LANE_LIMIT_NS ends the server with the holders and their
     * place (a holder stuck outside the gate, for example in a mod's own lock that this thread holds, is never seen by the gate's circle
     * check). The shutdown's own timeout runs only between steps, so without this a stuck holder kept the server here for good.
     */
    /** nested lane waits of the Server thread (only it serves steps, so a plain field). */
    private static int laneDepth;
    static final int LANE_DEPTH = Integer.getInteger(rustcore.RubyProperties.key("ruby.free.serverLaneDepth"), 4);

    static Runnable laneServe(Global g, Gate.Lane lane) {
        long t0 = System.nanoTime();
        return () -> {
            // a step served here may wait for a lane in turn and serve again; past LANE_DEPTH nested waits this one only
            // waits, so a long queue behind a held lane no longer grows the stack step by step. (The order inside a section, S2 before
            // S1, is the item-23 lane change: a region holds a lane only for the read or write itself.)
            if (laneDepth < LANE_DEPTH) {
                laneDepth++;
                try {
                    g.serveSteps();
                } finally {
                    laneDepth--;
                }
            } else java.util.concurrent.locks.LockSupport.parkNanos(200_000L);
            long w = System.nanoTime() - t0;
            if (w > 5_000_000_000L) ((ServerTimes) g.server).rustcore$keepAlive(Global.KEEP_BEHIND_MS);
            if (LANE_LIMIT_NS > 0 && w > LANE_LIMIT_NS) {
                StringBuilder b = new StringBuilder("[free] the Server thread waited ").append(w / 1_000_000_000L)
                    .append(" s for saved data ").append(lane).append(" in a chunk step (-Druby.free.serverLaneLimitMs): ").append(g.gate.waits());
                for (java.util.Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                    if (!(e.getKey() instanceof RegionThread)) continue;
                    b.append("\n").append(e.getKey().getName()).append(" (").append(e.getKey().getState()).append(')');
                    StackTraceElement[] st = e.getValue();
                    for (int i = 0; i < Math.min(16, st.length); i++) b.append("\n\tat ").append(st[i]);
                }
                throw new IllegalStateException(b.toString());
            }
        };
    }

    /**
     * Item 21: -Druby.free.createRailwayLane=false falls back to a STOP for every Create railway network access from a region thread.
     */
    public static final boolean CREATE_RAILWAY_LANE = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.createRailwayLane")));
    /** Item 21: single global Gate.Lane for Create's cross-dimension railway state (Create.RAILWAYS, TrackGraph, TrackGraphSync, signals, stations, trains). */
    private static final Gate.Lane CREATE_RAILWAY = new Gate.Lane("create-railway", CREATE_RAILWAY_SHORT);
    /** Item 21: region-thread units that took the Create railway lane, total region-thread calls, and Server thread accesses outside a step while a region held it. */
    public static final java.util.concurrent.atomic.AtomicLong createRailwayLanes = new java.util.concurrent.atomic.AtomicLong(), createRailwayCalls = new java.util.concurrent.atomic.AtomicLong(), createRailwayServerOverlaps = new java.util.concurrent.atomic.AtomicLong();

    /**
     * Item 21: serializes all region-thread and Server-thread chunk-step accesses to Create's global railway network onto one Gate.Lane
     * until the current unit (or step) ends. In the window (GlobalRailwayManager.tick, TrackGraphSync.serverTick, playerLogin) all
     * regions are parked and held by the Server thread already. Inside a cell or with -Druby.free.createRailwayLane=false, falls back
     * to a STOP. Without Create or outside free mode this is never called / returns at once.
     */
    public static void createRailway() {
        RegionThread t = regionThread();
        if (t == null) {
            Global g = Global.current();
            if (g == null || Thread.currentThread() != g.thread || g.windowOpen || !CREATE_RAILWAY_LANE) return;
            if (!g.gate.serverLane(CREATE_RAILWAY, laneServe(g, CREATE_RAILWAY)) && !CREATE_RAILWAY.holders.isEmpty() && createRailwayServerOverlaps.incrementAndGet() == 1)
                LOG.info("[free] item 21: first Server thread access to Create railway outside a step while a region held its lane",
                    new Throwable("where (not an error)"));
            return;
        }
        Ctx c = t.gateCtx();
        if (!c.inUnit) return;
        createRailwayCalls.incrementAndGet();
        if (!CREATE_RAILWAY_LANE || t.inCell()) {
            stopAll("create railway");
            return;
        }
        if (c.held.contains(CREATE_RAILWAY) || c.held.contains(t.gate.stopRes())) return;
        createRailwayLanes.incrementAndGet();
        if (Isolate.ON) t.markWide();
        t.gate.lane(c, CREATE_RAILWAY);
    }

    /** Shared or global work started on a pool thread (a command, a change of dimension): all other regions stand still until the unit ends. */
    public static void stopAll(String why) {
        RegionThread t = regionThread();
        if (t == null) return;
        Ctx c = t.gateCtx();
        if (!c.inUnit) return;
        t.stops++;
        if (Isolate.ON) t.markWide();
        t.scheduler.global.stopFor(why);
        if (!t.inCell()) {
            t.gate.stopAll(c);
            return;
        }
        // In a cell: the other cells stand still first, then the STOP is taken with the region's context (rustcore.region.FreeCells).
        t.borrow(c, rustcore.region.Why.EVERYONE);
        try {
            t.gate.stopAll(c);
        } finally {
            t.giveBack(c);
        }
    }

    /**
     * ServerLevel.onBlockStateChange starts on this thread: its two server.execute tasks (PoiManager.remove / add of the changed position)
     * may run under the POI LEAF lock instead of a STOP when the position is on this thread's own region (see poiHere).
     */
    public static void poiBegin(FreeLevel fl, int x, int z) {
        RegionThread t = regionThread();
        if (t == null) return;
        if (t.poiTask++ == 0) {
            // Checked only when a task is sent (poiHere): most block changes send none.
            t.poiLocal = fl != null;
            t.poiLevel = fl;
            t.poiX = x;
            t.poiZ = z;
        } else {
            t.poiLocal = false; // nested: keep the STOP
        }
    }

    public static void poiEnd() {
        RegionThread t = regionThread();
        if (t != null && t.poiTask > 0) t.poiTask--;
    }

    /**
     * True if a server task asked for now is the POI update of onBlockStateChange for a position on the own region, inside a unit. Its body
     * only touches the level's PoiManager (and DebugPackets, empty outside development); other regions are at least Land.JOIN sections
     * (128 blocks) away, further than any POI change reaches (the village distance spreads 6 sections, 96 blocks), and every POI access
     * holds LEAF, so running it under LEAF gives the same POI state at the same point of the tick as the STOP did.
     */
    static boolean poiHere() {
        RegionThread t = regionThread();
        if (t == null || t.poiTask <= 0 || !t.poiLocal || !t.gateCtx().inUnit) return false;
        return poiAlone(t.poiLevel, t.poiX, t.poiZ, t.gateOwnerData());
    }

    /**
     * The position is on the own region and no other region has land within 3 sections (192 blocks) of its section: POI searches of
     * other regions read PoiSection records lazily outside LEAF (PoiManager.getInSquare, for example findLightningRod with radius 128,
     * that is 9 chunks), so a POI change at the edge of a region keeps the STOP. Land does not change while regions tick.
     */
    private static boolean poiAlone(FreeLevel fl, int x, int z, RegionData own) {
        if (fl == null || own == null || fl.zoneAt(x, z) != own) return false;
        long key = FreeLevel.sectionOfBlock(x, z);
        int sx = Land.sx(key), sz = Land.sz(key);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                Region o = fl.land.owner(Land.key(sx + dx, sz + dz));
                if (o != null && o != own.region && o != fl.land.VOID) return false;
            }
        }
        return true;
    }

    /** Before a pool thread inside a cell changes shared data of its own region that the prototype hooks do not cover: the other cells stand still. */
    public static void cellHold(rustcore.region.Why why) {
        if (Thread.currentThread() instanceof RegionThread t && t.inCell()) rustcore.region.FreeCells.holdForFree(why);
    }

    /** Server tasks run in place nested deeper than this on one region thread go to the next window (see {@link #taskLoops}). */
    static final int HERE_MAX = 16;
    private static final java.util.Set<Class<?>> LOOPED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static volatile long loopedTasks;

    /**
     * server.execute on a region thread inside a task that this thread runs in place for the server, with a task of a class that is
     * already running here (or nested {@link #HERE_MAX} deep). That is a mod that waits for the Server thread: "not on the Server thread,
     * so run this later with server.execute", as Cupboard-like guards of addFreshEntity do. On the Server thread the original runs the
     * task at once and the mod's check passes; run at once here, the task is again not on the Server thread and queues itself again,
     * without end (a StackOverflowError on the region thread). Such a task goes to the next window instead, where it runs on the Server
     * thread, once; the add or whatever it does lands one window later than in the original. Logged once per task class, with the mod.
     */
    public static boolean taskLoops(Runnable task) {
        if (!(Thread.currentThread() instanceof RegionThread t) || t.hereDepth == 0) return false;
        Class<?> k = task.getClass();
        boolean loop = t.hereDepth >= HERE_MAX;
        for (int i = 0; i < t.hereDepth && i < HERE_MAX && !loop; i++) loop = t.hereTasks[i] == k;
        if (!loop) return false;
        loopedTasks++;
        if (LOOPED.add(k)) Global.LOG.info("[free] a server task ({}) queued itself again from inside itself on a region thread ({} deep): {} waits for the Server thread there; "
            + "the task now runs in the next window, on the Server thread (logged once per task class)", k.getName(), t.hereDepth,
            ModFrames.of(Thread.currentThread().getStackTrace()));
        return true;
    }

    /** Around a server task this region thread runs in place (rustcore.mixin.free.ServerTaskMixin). */
    public static void taskIn(Runnable task) {
        if (!(Thread.currentThread() instanceof RegionThread t)) return;
        if (t.hereDepth < HERE_MAX) t.hereTasks[t.hereDepth] = task.getClass();
        t.hereDepth++;
    }

    public static void taskOut() {
        if (!(Thread.currentThread() instanceof RegionThread t) || t.hereDepth == 0) return;
        t.hereDepth--;
        if (t.hereDepth < HERE_MAX) t.hereTasks[t.hereDepth] = null;
    }

    /**
     * A task of the server that a region thread runs at once (Global.runHere): 0 if not such a call; otherwise the other regions are stopped
     * now, 1 if the unit held the STOP before, 2 if it was taken for this task alone (see {@link #endTask}).
     */
    static int stopAllForTask() {
        RegionThread t = regionThread();
        if (t == null) return 0;
        Ctx c = t.gateCtx();
        if (!c.inUnit) return 0;
        t.stops++;
        // ISOLATE: the STOP of a single task is given back before the unit ends (endTask); a throw of this unit is not isolated even so.
        if (Isolate.ON) t.markWide();
        t.scheduler.global.stopFor("server task");
        if (!t.inCell()) return t.gate.stopForTask(c) ? 2 : 1;
        // In a cell: the other cells stand still first, then the STOP is taken with the region's context (rustcore.region.FreeCells).
        t.borrow(c, rustcore.region.Why.EVERYONE);
        try {
            return t.gate.stopForTask(c) ? 2 : 1;
        } finally {
            t.giveBack(c);
        }
    }

    /**
     * After a task run by Global.runHere: a STOP taken for it alone is given back, so the other regions go on while this unit continues
     * (R5S). A STOP that a stopAll inside the task wants until the unit ends (saved data, dimension, command) stays.
     */
    static void endTask(int here) {
        if (here != 2) return;
        RegionThread t = regionThread();
        if (t == null) return;
        Ctx c = t.gateCtx();
        if (!t.inCell()) {
            t.gate.endTaskStop(c);
            return;
        }
        t.borrow(c, rustcore.region.Why.EVERYONE);
        try {
            t.gate.endTaskStop(c);
        } finally {
            t.giveBack(c);
        }
    }

    /**
     * ServerChunkCache.getChunk on a pool thread. A chunk that is there is taken from its holder (the original returns from its
     * Server-thread cache or waits for the Server thread). A missing one is loaded by the original off-thread route, which waits for the
     * Server thread; meanwhile the region is lent to its chunk steps.
     */
    public static ChunkAccess chunk(ServerChunkCache cache, int x, int z, ChunkStatus status, boolean load) {
        RegionThread t = (RegionThread) Thread.currentThread();
        ChunkHolder h = holder(t, cache.chunkMap, ChunkPos.asLong(x, z));
        if (h != null) {
            // 1.21: GenerationChunkHolder answers the chunk itself (getNow + orElse, no Optional), what left() did in 1.20.1.
            ChunkAccess c = h.getChunkIfPresentUnchecked(status);
            if (c != null) return c;
        }
        if (!load) return null;
        t.chunkWaits++;
        if (!t.inCell()) return t.gate.lend(t.ctx, FreeLevel.sectionOfChunk(x, z), FreeLevel.of(cache.level), ChunkPos.asLong(x, z), () -> CompletableFuture.supplyAsync(() -> cache.getChunk(x, z, status, true), ((ChunkMapAccess) cache.chunkMap).rustcore$mainExecutor()).join());
        // In a cell: the chunk steps that run meanwhile may enter this region, so the other cells stand still first.
        Ctx c = t.gateCtx();
        t.borrow(c, rustcore.region.Why.LOAD);
        try {
            return t.gate.lend(c, FreeLevel.sectionOfChunk(x, z), FreeLevel.of(cache.level), ChunkPos.asLong(x, z), () -> CompletableFuture.supplyAsync(() -> cache.getChunk(x, z, status, true), ((ChunkMapAccess) cache.chunkMap).rustcore$mainExecutor()).join());
        } finally {
            t.giveBack(c);
        }
    }

    /** The full chunk {@link #chunk} would answer without waiting, or null (LevelChunkReadMixin). */
    public static LevelChunk loaded(ServerChunkCache cache, int x, int z) {
        ChunkHolder h = holder((RegionThread) Thread.currentThread(), cache.chunkMap, ChunkPos.asLong(x, z));
        return h != null && h.getChunkIfPresentUnchecked(ChunkStatus.FULL) instanceof LevelChunk c ? c : null;
    }

    /** ServerChunkCache.getChunkNow on a pool thread (the original answers null off the Server thread). */
    public static LevelChunk chunkNow(ServerChunkCache cache, int x, int z) {
        ChunkHolder h = holder((RegionThread) Thread.currentThread(), cache.chunkMap, ChunkPos.asLong(x, z));
        if (h == null) return null;
        return h.getChunkIfPresent(ChunkStatus.FULL) instanceof LevelChunk c ? c : null;
    }

    /** getVisibleChunkIfPresent, through the thread's holder cache (A5b, HolderCache). */
    private static ChunkHolder holder(RegionThread t, net.minecraft.server.level.ChunkMap map, long p) {
        HolderCache hc = t.holders;
        hc.calls++;
        return HolderCache.ON ? hc.get(map, p) : ((ChunkMapAccess) map).rustcore$visible(p);
    }

    // A cell helper must borrow its owning region, not lend its own unused context.
    private static <T> T ticketCall(ServerChunkCache cache, ChunkPos pos, java.util.function.Supplier<T> action) {
        var executor = ((ChunkMapAccess) cache.chunkMap).rustcore$mainExecutor();
        RegionThread t = (RegionThread) Thread.currentThread();
        Ctx context = t.gateCtx();
        boolean cell = t.inCell();
        if (cell) t.borrow(context, rustcore.region.Why.TICKET);
        try {
            return t.gate.lend(context, FreeLevel.sectionOfChunk(pos.x, pos.z), FreeLevel.of(cache.level), pos.toLong(),
                () -> CompletableFuture.supplyAsync(action, executor).join());
        } finally {
            if (cell) t.giveBack(context);
        }
    }

    /** Ticket creation and distance propagation must finish together; do not wait on the load itself. */
    public static CompletableFuture<?> loadTicket(ServerChunkCache cache, net.minecraft.server.level.TicketType type, ChunkPos pos, int radius) {
        return ticketCall(cache, pos, () -> cache.addTicketAndLoadWithRadius(type, pos, radius));
    }

    // setChunkForced needs the real return value to decide whether to load the chunk.
    public static boolean forceChunk(ServerChunkCache cache, ChunkPos pos, boolean add) {
        return ticketCall(cache, pos, () -> {
            boolean changed = cache.updateChunkForced(pos, add);
            if (changed && Lockstep.on()) ((rustcore.mixin.free.ChunkCacheAccess) cache).rustcore$updateDistances();
            return changed;
        });
    }

    /** A lockstep worker lends its region while the server applies the ticket in executor order. */
    public static boolean ticketLater(ServerChunkCache cache, ChunkPos pos, Runnable again) {
        if (!onRegionThread()) {
            if (Global.threadsOn() && Lockstep.on() && Thread.currentThread() == RegionData.serverThread) {
                FreeLevel fl = FreeLevel.of(cache.level);
                if (fl != null) fl.ticketsChanged = true;
            }
            return false;
        }
        if (Lockstep.on()) {
            ticketCall(cache, pos, () -> {
                again.run();
                ((rustcore.mixin.free.ChunkCacheAccess) cache).rustcore$updateDistances();
                return null;
            });
        } else ((ChunkMapAccess) cache.chunkMap).rustcore$mainExecutor().execute(again);
        return true;
    }

    /**
     * R11S: ChunkMap.move on a pool thread (a spectator's camera, every tick) runs updatePlayer only on the tracker entries of regions this
     * thread holds now (its own, entered ones, all of them under a STOP); the player's own entry always stays. The entries of other
     * regions, whose threads may use their seenBy and entity right now, see the player in the window (RegionTracker.showMoved), as players
     * that changed section in a region tick do. Returns the list to walk.
     */
    public static it.unimi.dsi.fastutil.objects.ObjectArrayList<Object> trackedHere(net.minecraft.server.level.ServerPlayer p, it.unimi.dsi.fastutil.objects.ObjectArrayList<Object> tracked) {
        RegionThread t = regionThread();
        FreeLevel fl = t == null ? null : FreeLevel.of(p.level());
        if (fl == null) return tracked;
        it.unimi.dsi.fastutil.objects.ObjectArrayList<Object> here = new it.unimi.dsi.fastutil.objects.ObjectArrayList<>(tracked.size());
        java.util.Map<RegionData, Boolean> held = new java.util.IdentityHashMap<>();
        // In a cell: updatePlayer changes seenBy of entries whose entities other cells tick and broadcast now, so they stand still
        // first (players belong to no cell); then the region context (a helper has none of its own in the unit).
        if (t.inCell()) rustcore.region.FreeCells.holdForFree(rustcore.region.Why.PLAYER);
        Ctx c = t.gateCtx();
        for (Object o : tracked) {
            net.minecraft.world.entity.Entity e = ((rustcore.mixin.free.TrackedAccess) o).rustcore$entity();
            if (e == p || held.computeIfAbsent(RegionTracker.owner(fl, e), d -> t.gate.mayTouch(c, d.region))) here.add(o);
        }
        if (here.size() < tracked.size()) fl.movedPlayers.add(p);
        return here;
    }

    /**
     * The POI LEAF lock (PoiLeafMixin, PoiManagerMixin, ServerTaskMixin's POI path) in part 1e, taken already while the verdict is
     * pending (Global.mayStart): a mod thread that is inside a POI call off the Server thread (C2ME chunk IO, for example) when free
     * regions start then holds the lock, so no region thread enters POI data beside it. Taking a lock alone changes nothing a call does.
     * Once the verdict refused regions it is not taken any more; leafUnlock gives back only a lock this thread holds, so a call that
     * began with the lock ends without it.
     * This one is the write lock, for a call that may change POI data.
     */
    public static void leafLock() {
        if (!Global.THREADS || !Global.mayStart()) return;
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) {
            t.leaf.write(true);
            return;
        }
        writeLock(true);
    }

    /**
     * LEAF for a call that only reads POI data: the read lock, shared with other readers. A thread that holds the write lock takes the
     * write lock again (reentrant), so leafUnlock gives back the right one. The caller checks under this lock whether the call really only
     * reads (for example that the section is already there) and, if not, calls leafReadToWrite before the call's body runs: a read lock is
     * never upgraded.
     */
    public static void leafRead() {
        if (!Global.THREADS || !Global.mayStart()) return;
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) {
            t.leaf.read();
            return;
        }
        if (LEAF_WRITE.isHeldByCurrentThread()) {
            LEAF_WRITE.lock();
            return;
        }
        // Inside a cell the other cells stand still first, as for the write lock (see writeLock): a reader blocks writers too.
        if (LEAF.getReadHoldCount() == 0) cellHold(rustcore.region.Why.POI);
        LEAF_READ.lock();
    }

    /**
     * After leafRead, at the entry of the call: it will change POI data after all. The read lock is given back and the write lock taken
     * (the cells stand still already). Nothing of the call has run yet, so the call runs as if it had taken the write lock at once.
     */
    public static void leafReadToWrite() {
        if (!Global.THREADS || !Global.mayStart()) return;
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) {
            t.leaf.readToWrite();
            return;
        }
        if (LEAF_WRITE.isHeldByCurrentThread()) return; // leafRead took the write lock again: exclusive already
        if (LEAF.getReadHoldCount() > 0) LEAF_READ.unlock();
        writeLock(false);
    }

    private static void writeLock(boolean hold) {
        if (!LEAF_WRITE.isHeldByCurrentThread()) {
            int reads = LEAF.getReadHoldCount();
            if (reads > 0) {
                // A call that changes POI data inside one that only reads: none of the readers (get, getOrLoad of a present section, the
                // column readers of a loaded column, sectionsToVillage without queued work) calls one. A read lock cannot be upgraded
                // (waiting would never end), so the reads are given back, the write lock taken and the reads taken again under it.
                if (LEAF_UPGRADES.getAndIncrement() == 0) LOG.warn("[free] LEAF: a POI change inside a POI read; the read lock is given back for it", new IllegalStateException("LEAF read -> write"));
                for (int i = 0; i < reads; i++) LEAF_READ.unlock();
                LEAF_WRITE.lock();
                for (int i = 0; i < reads; i++) LEAF_READ.lock();
                if (Isolate.ON && Thread.currentThread() instanceof RegionThread t) t.markWide();
                return;
            }
            // Inside a cell (rustcore.region.FreeCells) the other cells stand still before the lock is taken: a prototype hook inside the
            // locked part may wait for them, and one of them blocked on this lock would never stop.
            if (hold) cellHold(rustcore.region.Why.POI);
        }
        LEAF_WRITE.lock();
        if (Isolate.ON && Thread.currentThread() instanceof RegionThread t) t.markWide();
    }

    /** Gives back the LEAF lock of the call that returns now: the write lock if this thread holds it (see leafRead), else a read lock. */
    public static void leafUnlock() {
        // Ungated: it gives back only a lock this thread holds, so a call that began with the lock ends without it even if threadsOn changed.
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) {
            t.leaf.unlock();
            return;
        }
        if (LEAF_WRITE.isHeldByCurrentThread()) LEAF_WRITE.unlock();
        else if (LEAF.getReadHoldCount() > 0) LEAF_READ.unlock();
    }

    /** ISOLATE: does this thread hold the LEAF write lock (a unit that ends holding it left POI data half changed)? A read lock changes nothing. */
    public static boolean leafHeld() {
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) return t.leaf.held();
        return LEAF_WRITE.isHeldByCurrentThread();
    }

    /** Does this thread hold the LEAF lock at all, read or write? */
    public static boolean leafHeldAny() {
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) return t.leaf.heldAny();
        return LEAF_WRITE.isHeldByCurrentThread() || LEAF.getReadHoldCount() > 0;
    }

    /** At the end of a unit: a LEAF lock (write or read) left by an exception is given back. */
    static void leafRelease(RegionThread t) {
        if (LEAF_DEPTH) {
            // Called by t itself; the counted holds are the ones the lock counted before, each one a leak as before.
            int n = t.leaf.release();
            if (n > 0) t.leafLeaks += n;
            return;
        }
        while (LEAF_WRITE.isHeldByCurrentThread()) {
            LEAF_WRITE.unlock();
            t.leafLeaks++;
        }
        while (LEAF.getReadHoldCount() > 0) {
            LEAF_READ.unlock();
            t.leafLeaks++;
        }
    }

    /** At the end of a global tick on the Server thread. */
    static int leafReleaseServer() {
        int n = 0;
        while (LEAF_WRITE.isHeldByCurrentThread()) {
            LEAF_WRITE.unlock();
            n++;
        }
        while (LEAF.getReadHoldCount() > 0) {
            LEAF_READ.unlock();
            n++;
        }
        return n;
    }

    /**
     * PoiManager.sectionsToVillage, under the read lock: true if the village distance tracker has no update queued, so that its
     * runAllUpdates returns at once (DynamicGraphMinFixedPoint.runUpdates checks the same queue first) and the call only reads the levels.
     * False when the tracker cannot be read: the call takes the write lock as before.
     */
    public static boolean villageQuiet(Object poiManager) {
        java.lang.invoke.MethodHandle get = PoiFields.TRACKER;
        if (get == null) return false;
        try {
            Object tracker = (Object) get.invokeExact(poiManager);
            return tracker instanceof rustcore.mixin.free.PoiGraphAccess g && g.rustcore$leafQueue().isEmpty();
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * Lithium-family getWithinChunkColumn / getInChunkColumn, under the read lock: true if their column index has the column, so that
     * getNonEmptyPOISections does not read it (readColumn changes the maps). False when the index cannot be read: the write lock as before.
     */
    public static boolean columnLoaded(Object storage, int x, int z) {
        java.lang.invoke.MethodHandle get = PoiFields.COLUMNS;
        if (get == null) return false;
        try {
            return (Object) get.invokeExact(storage) instanceof it.unimi.dsi.fastutil.longs.Long2ObjectMap<?> m && m.get(ChunkPos.asLong(x, z)) != null;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * At the return of PoiManager.sectionsToVillage, which took LEAF at its start: a check that the lock is still held (a nested call that
     * gave back more than it took would leave the tracker unprotected). Counted and reported once with the stack; nothing else changes.
     */
    public static void leafCheckHeld() {
        if (!Global.threadsOn() || leafHeldAny()) return;
        if (LEAF_LOST.getAndIncrement() == 0) LOG.warn("[free] LEAF: sectionsToVillage returns without the lock it took", new IllegalStateException("LEAF lost"));
    }

    /** The fields read by villageQuiet and columnLoaded, found once by type and name; null if missing (then always the write lock). */
    private static final class PoiFields {
        static final java.lang.invoke.MethodHandle TRACKER = find(net.minecraft.world.entity.ai.village.poi.PoiManager.class, f -> net.minecraft.world.level.lighting.DynamicGraphMinFixedPoint.class.isAssignableFrom(f.getType()), "the village distance tracker of PoiManager", false);
        static final java.lang.invoke.MethodHandle COLUMNS = find(net.minecraft.world.level.chunk.storage.SectionStorage.class, f -> f.getName().contains("columns") && it.unimi.dsi.fastutil.longs.Long2ObjectMap.class.isAssignableFrom(f.getType()), "the column index of the POI storage", true);

        private static java.lang.invoke.MethodHandle find(Class<?> owner, java.util.function.Predicate<java.lang.reflect.Field> which, String what, boolean quietIfMissing) {
            java.lang.reflect.Field found = null;
            for (java.lang.reflect.Field f : owner.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || !which.test(f)) continue;
                if (found != null) {
                    LOG.warn("[free] LEAF: {} is not unique ({}, {}); its readers take the write lock", what, found.getName(), f.getName());
                    return null;
                }
                found = f;
            }
            if (found == null) {
                // The column index exists only with a Lithium-family mod, whose column readers are the only callers.
                if (!quietIfMissing) LOG.warn("[free] LEAF: {} was not found; its readers take the write lock", what);
                return null;
            }
            try {
                found.setAccessible(true);
                return java.lang.invoke.MethodHandles.lookup().unreflectGetter(found).asType(java.lang.invoke.MethodType.methodType(Object.class, Object.class));
            } catch (RuntimeException | IllegalAccessException e) {
                LOG.warn("[free] LEAF: {} cannot be read ({}); its readers take the write lock", what, e.toString());
                return null;
            }
        }
    }
}
