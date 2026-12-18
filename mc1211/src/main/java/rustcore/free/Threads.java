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

/** Pool-thread hook implementations; no-ops on other threads so vanilla behavior is preserved there. */
public final class Threads {
    /** Read/write LEAF lock around POI storage maps; no events, chunk access, or waits inside.
     * Read locks are never upgraded directly; a thread holding the write lock re-enters it on nested reads. */
    private static final ReentrantReadWriteLock LEAF = new ReentrantReadWriteLock();
    private static final ReentrantReadWriteLock.ReadLock LEAF_READ = LEAF.readLock();
    private static final ReentrantReadWriteLock.WriteLock LEAF_WRITE = LEAF.writeLock();
    private static final java.util.concurrent.atomic.AtomicLong LEAF_UPGRADES = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong LEAF_LOST = new java.util.concurrent.atomic.AtomicLong();
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    /** When enabled, region threads count nested LEAF holds in LeafDepth and acquire the lock only on the outermost call. */
    static final boolean LEAF_DEPTH = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.leafDepth"), "on").trim());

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

    /** Arms a one-shot isSameThread bypass for C2ME's async entity check around ChunkMap add/removeEntity
     * on region threads, where the tracker map is thread-safe. */
    public static void armSameThreadOnce() {
        if (!C2meCheck.ON) return;
        RegionThread t = regionThread();
        if (t != null) t.sameThreadOnce = true;
        // Startup probe thread stands in for a region thread so C2ME's check treats it the same way.
        else if (Probe.isProbe(Thread.currentThread())) Probe.sameThreadOnce = true;
    }

    public static void clearSameThreadOnce() {
        if (Thread.currentThread() instanceof RegionThread t) t.sameThreadOnce = false;
        else if (Probe.isProbe(Thread.currentThread())) Probe.sameThreadOnce = false;
    }

    /** Returns true once while armed, only when called directly by C2ME's async entity check
     * so BlockableEventLoop.execute/submit still see the real thread. */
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

    /** Checks frame 4 (caller of isSameThread) for C2ME's merged check. */
    private static boolean calledByC2meCheck() {
        StackWalker.StackFrame f = StackWalker.getInstance().walk(s -> s.skip(4).findFirst()).orElse(null);
        if (f != null && f.getMethodName().contains("preventAsyncEntity") && f.getClassName().equals(C2meCheck.CHUNK_MAP)) return true;
        if (!c2meMissLogged) {
            c2meMissLogged = true;
            LOG.warn("[free] C2ME entity check: isSameThread asked while armed by {} instead of C2ME's check; it gets the real answer (logged once)",
                    f == null ? null : f.getClassName() + "." + f.getMethodName());
        }
        return false;
    }

    private static volatile boolean c2meMissLogged;

    /** True if r is the level random lent to the current region thread for this unit. */
    public static boolean borrowsRandom(Object r) {
        return Thread.currentThread() instanceof RegionThread t && t.borrowedRandom == r;
    }

    private static final class C2meCheck {
        static final String CHUNK_MAP = net.minecraft.server.level.ChunkMap.class.getName();
        static final boolean ON = find();

        /** Falls back to armed if ChunkMap method reflection fails; the caller check still gates it. */
        private static boolean find() {
            try {
                return java.util.Arrays.stream(net.minecraft.server.level.ChunkMap.class.getDeclaredMethods())
                        .anyMatch(m -> m.getName().contains("preventAsyncEntity"));
            } catch (Throwable e) {
                LOG.warn("[free] C2ME entity check: cannot list ChunkMap's methods ({}); the one-shot answer stays armed, gated by the caller check", e.toString());
                return true;
            }
        }
    }

    /** Enables lock-guarded additions to GCA's planned auto-fish actions list. */
    public static final boolean GCA_AUTO_FISH = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.gcaAutoFish", false));

    private static final boolean CARPET_PROFILER = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.carpetProfiler", false));

    /** True on region threads when Carpet's profiler should be skipped. */
    public static boolean carpetProfilerOff() {
        return CARPET_PROFILER && Thread.currentThread() instanceof RegionThread;
    }

    public static boolean onRegionThread() {
        return regionThread() != null;
    }

    /** Holds another region until the current unit ends before mutating its data. */
    static void touch(RegionData target) {
        if (!(Thread.currentThread() instanceof RegionThread t)) return;
        RegionData own = t.data;
        if (own == null || target == null) return;
        // Pause sibling cells before mutating region lists.
        if (t.inCell()) rustcore.region.FreeCells.holdForFree(own == target ? rustcore.region.Why.LIST : rustcore.region.Why.FREE);
        if (own == target) return;
        t.enter(target.region);
    }

    /** Enters the entity's owner region, re-checking in case ownership transferred concurrently. */
    public static void touchOwner(FreeEntity e) {
        if (!(Thread.currentThread() instanceof RegionThread t) || t.data == null) return;
        for (RegionData d = e.rustcore$zone(), seen = null; d != null && d != seen; d = e.rustcore$zone()) {
            touch(d);
            seen = d;
        }
    }

    /** Skips touchOwner for own-region entities inside a cell; ownership cannot change while held
     * and cross-cell moves are already gated by Phase.move. */
    public static void touchOwnerMove(FreeEntity e) {
        if (Thread.currentThread() instanceof RegionThread t && t.inCell() && e.rustcore$zone() == t.data) return;
        touchOwner(e);
    }

    public static void touch(Object level, int blockX, int blockZ) {
        if (!(Thread.currentThread() instanceof RegionThread t) || t.data == null) return;
        FreeLevel fl = FreeLevel.of(level);
        if (fl == null) return;
        RegionData target = fl.zoneAt(blockX, blockZ);
        if (target != t.data) t.enter(target.region);
    }

    public static void touchMove(net.minecraft.world.entity.Entity entity, int blockX, int blockZ) {
        if (!(Thread.currentThread() instanceof RegionThread t) || t.data == null) return;
        FreeLevel fl = FreeLevel.of(entity.level());
        if (fl == null) return;
        RegionData target = fl.zoneAt(entity, blockX, blockZ);
        if (target != t.data) t.enter(target.region);
    }

    public static final boolean SAVED_DATA_LANE = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.savedDataLane")));
    /** Releases saved-data lanes at itemEnd instead of holding them until unit end when true. */
    public static final boolean SAVED_DATA_SHORT = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.savedDataShort")));

    private static final boolean CREATE_RAILWAY_SHORT = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.createRailwayShort")));
    public static final boolean ITEM_END = SAVED_DATA_SHORT || ModLanes.SHORT || CREATE_RAILWAY_SHORT;

    /** Releases contended short lanes after each entity, block entity, or scheduled tick once its slice elapses. */
    public static void itemEnd() {
        if (!(Thread.currentThread() instanceof RegionThread t)) return;
        Ctx c = t.gateCtx();
        if (Gate.shortDue(c, SAVED_DATA_SLICE_NS)) t.gate.releaseShort(c);
    }

    /** Time slice before a contended saved-data lane is yielded at item end. */
    static final long SAVED_DATA_SLICE_NS = Long.getLong(rustcore.RubyProperties.key("ruby.free.savedDataSliceUs"), 1000L) * 1000L;

    public static final boolean SAFE_SAVED_DATA = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.safeSavedData")));
    public static volatile boolean cableFacadesLevelMapSafe, puffishSkillsSafe, adAstraPlanetSafe;

    /** True when this cached SavedData uses concurrent maps and needs no Gate.Lane on cache hits. */
    public static boolean savedDataFree(String name) {
        if (!SAFE_SAVED_DATA) return false;
        if ("cable_facades_saved_data".equals(name)) return cableFacadesLevelMapSafe;
        if ("puffish_skills".equals(name)) return puffishSkillsSafe;
        if ("adastra_planet_data".equals(name)) return adAstraPlanetSafe;
        return false;
    }
    public static final java.util.concurrent.atomic.AtomicLong savedDataLanes = new java.util.concurrent.atomic.AtomicLong(), savedDataServerOverlaps = new java.util.concurrent.atomic.AtomicLong();

    /** Acquires the per-file lane for a cached DimensionDataStorage read on region threads or Server chunk steps.
     * Cache misses and writes still take STOP; Server-thread reads outside a step only count overlaps. */
    public static void savedDataHit(Gate.Lane lane) {
        RegionThread t = regionThread();
        if (t == null) {
            Global g = Global.current();
            if (g == null || Thread.currentThread() != g.thread || g.windowOpen || !SAVED_DATA_LANE) return;
            // In a chunk step, wait for the lane while serving other steps; outside a step, only count overlaps.
            if (!g.gate.serverLane(lane, laneServe(g, lane)) && g.gate.laneHeld(lane) && savedDataServerOverlaps.incrementAndGet() == 1)
                LOG.info("[free] saved data lane: first Server thread read of saved data outside a step while a region held its lane ({})", lane,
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
            t.gate.pinStop(c);
            return;
        }
        savedDataLanes.incrementAndGet();
        if (Isolate.ON) t.markWide();
        t.gate.lane(c, lane);
    }

    static final long LANE_LIMIT_NS = Long.getLong(rustcore.RubyProperties.key("ruby.free.serverLaneLimitMs"), 60_000L) * 1_000_000L;

    private static int laneDepth;
    static final int LANE_DEPTH = Integer.getInteger(rustcore.RubyProperties.key("ruby.free.serverLaneDepth"), 4);

    /** Serves pending chunk steps while the Server thread waits on a lane, bounding recursion to LANE_DEPTH
     * and aborting after LANE_LIMIT_NS with region stack traces. */
    static Runnable laneServe(Global g, Gate.Lane lane) {
        long t0 = System.nanoTime();
        return () -> {
            // Bound nested chunk-step serving to LANE_DEPTH to prevent stack growth behind a held lane.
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

    public static final boolean CREATE_RAILWAY_LANE = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.createRailwayLane")));
    /** Global lane serializing Create's cross-dimension railway state. */
    private static final Gate.Lane CREATE_RAILWAY = new Gate.Lane("create-railway", CREATE_RAILWAY_SHORT);
    public static final java.util.concurrent.atomic.AtomicLong createRailwayLanes = new java.util.concurrent.atomic.AtomicLong(), createRailwayCalls = new java.util.concurrent.atomic.AtomicLong(), createRailwayServerOverlaps = new java.util.concurrent.atomic.AtomicLong();

    /** Serializes region-thread and Server chunk-step accesses to Create's global railway network onto one lane.
     * Falls back to STOP inside a cell or when CREATE_RAILWAY_LANE is disabled. */
    public static void createRailway() {
        RegionThread t = regionThread();
        if (t == null) {
            Global g = Global.current();
            if (g == null || Thread.currentThread() != g.thread || g.windowOpen || !CREATE_RAILWAY_LANE) return;
            if (!g.gate.serverLane(CREATE_RAILWAY, laneServe(g, CREATE_RAILWAY)) && !CREATE_RAILWAY.holders.isEmpty() && createRailwayServerOverlaps.incrementAndGet() == 1)
                LOG.info("[free] railway lane: first Server thread access to Create railway outside a step while a region held its lane",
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

    /** Stops all other regions until the current unit ends for shared or global work. */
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
        // Pause sibling cells first, then take STOP on the region's gate context.
        t.borrow(c, rustcore.region.Why.EVERYONE);
        try {
            t.gate.stopAll(c);
        } finally {
            t.giveBack(c);
        }
    }

    /** Marks a ServerLevel.onBlockStateChange so its POI tasks may run under LEAF instead of STOP. */
    public static void poiBegin(FreeLevel fl, int x, int z) {
        RegionThread t = regionThread();
        if (t == null) return;
        if (t.poiTask++ == 0) {
            t.poiLocal = fl != null;
            t.poiLevel = fl;
            t.poiX = x;
            t.poiZ = z;
        } else {
            t.poiLocal = false;
        }
    }

    public static void poiEnd() {
        RegionThread t = regionThread();
        if (t != null && t.poiTask > 0) t.poiTask--;
    }

    /** True if the current server task is a local POI update that can safely run under LEAF. */
    static boolean poiHere() {
        RegionThread t = regionThread();
        if (t == null || t.poiTask <= 0 || !t.poiLocal || !t.gateCtx().inUnit) return false;
        return poiAlone(t.poiLevel, t.poiX, t.poiZ, t.gateOwnerData());
    }

    /** Requires no other region within 3 sections (192 blocks) because cross-region POI searches
     * read PoiSection records lazily outside LEAF. */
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

    /** Pauses sibling cells before mutating shared own-region data not covered by cell hooks. */
    public static void cellHold(rustcore.region.Why why) {
        if (Thread.currentThread() instanceof RegionThread t && t.inCell()) rustcore.region.FreeCells.holdForFree(why);
    }

    static final int HERE_MAX = 16;
    private static final java.util.Set<Class<?>> LOOPED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static volatile long loopedTasks;

    /** Defers a server.execute task to the next Server-thread window if it re-queues its own class
     * recursively on a region thread (or exceeds HERE_MAX), preventing StackOverflowError. */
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

    /** Takes STOP for an inline server task: returns 0 if not in a unit, 1 if already held,
     * or 2 if acquired for this task alone (to be released in endTask). */
    static int stopAllForTask() {
        RegionThread t = regionThread();
        if (t == null) return 0;
        Ctx c = t.gateCtx();
        if (!c.inUnit) return 0;
        t.stops++;
        if (Isolate.ON) t.markWide();
        t.scheduler.global.stopFor("server task");
        if (!t.inCell()) return t.gate.stopForTask(c) ? 2 : 1;
        t.borrow(c, rustcore.region.Why.EVERYONE);
        try {
            return t.gate.stopForTask(c) ? 2 : 1;
        } finally {
            t.giveBack(c);
        }
    }

    /** Releases a STOP acquired solely for an inline server task; keeps any STOP promoted by stopAll inside it. */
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

    /** Pool-thread ServerChunkCache.getChunk: returns loaded chunks from their holder,
     * or lends the region while waiting on the Server thread to load a missing chunk. */
    public static ChunkAccess chunk(ServerChunkCache cache, int x, int z, ChunkStatus status, boolean load) {
        RegionThread t = (RegionThread) Thread.currentThread();
        ChunkHolder h = holder(t, cache.chunkMap, ChunkPos.asLong(x, z));
        if (h != null) {
            ChunkAccess c = h.getChunkIfPresentUnchecked(status);
            if (c != null) return c;
        }
        if (!load) return null;
        t.chunkWaits++;
        if (!t.inCell()) return t.gate.lend(t.ctx, FreeLevel.sectionOfChunk(x, z), FreeLevel.of(cache.level), ChunkPos.asLong(x, z), () -> CompletableFuture.supplyAsync(() -> cache.getChunk(x, z, status, true), ((ChunkMapAccess) cache.chunkMap).rustcore$mainExecutor()).join());
        // Pause sibling cells before lending, since chunk steps may enter this region.
        Ctx c = t.gateCtx();
        t.borrow(c, rustcore.region.Why.LOAD);
        try {
            return t.gate.lend(c, FreeLevel.sectionOfChunk(x, z), FreeLevel.of(cache.level), ChunkPos.asLong(x, z), () -> CompletableFuture.supplyAsync(() -> cache.getChunk(x, z, status, true), ((ChunkMapAccess) cache.chunkMap).rustcore$mainExecutor()).join());
        } finally {
            t.giveBack(c);
        }
    }

    /** Returns the full chunk if already loaded without waiting, or null. */
    public static LevelChunk loaded(ServerChunkCache cache, int x, int z) {
        ChunkHolder h = holder((RegionThread) Thread.currentThread(), cache.chunkMap, ChunkPos.asLong(x, z));
        return h != null && h.getChunkIfPresentUnchecked(ChunkStatus.FULL) instanceof LevelChunk c ? c : null;
    }

    /** Pool-thread ServerChunkCache.getChunkNow (vanilla returns null off the Server thread). */
    public static LevelChunk chunkNow(ServerChunkCache cache, int x, int z) {
        ChunkHolder h = holder((RegionThread) Thread.currentThread(), cache.chunkMap, ChunkPos.asLong(x, z));
        if (h == null) return null;
        return h.getChunkIfPresent(ChunkStatus.FULL) instanceof LevelChunk c ? c : null;
    }

    /** Looks up a visible chunk holder through the thread's holder cache. */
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

    /** Defers chunk ticket updates from a region thread; lockstep lends the region until applied. */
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

    /** Filters tracker entries for ChunkMap.move on a pool thread to regions currently held (plus the player).
     * Deferred entries are updated in the Server window via movedPlayers. */
    public static it.unimi.dsi.fastutil.objects.ObjectArrayList<Object> trackedHere(net.minecraft.server.level.ServerPlayer p, it.unimi.dsi.fastutil.objects.ObjectArrayList<Object> tracked) {
        RegionThread t = regionThread();
        FreeLevel fl = t == null ? null : FreeLevel.of(p.level());
        if (fl == null) return tracked;
        it.unimi.dsi.fastutil.objects.ObjectArrayList<Object> here = new it.unimi.dsi.fastutil.objects.ObjectArrayList<>(tracked.size());
        java.util.Map<RegionData, Boolean> held = new java.util.IdentityHashMap<>();
        // Pause sibling cells before updating tracker seenBy sets.
        if (t.inCell()) rustcore.region.FreeCells.holdForFree(rustcore.region.Why.PLAYER);
        Ctx c = t.gateCtx();
        for (Object o : tracked) {
            net.minecraft.world.entity.Entity e = ((rustcore.mixin.free.TrackedAccess) o).rustcore$entity();
            if (e == p || held.computeIfAbsent(RegionTracker.owner(fl, e), d -> t.gate.mayTouch(c, d.region))) here.add(o);
        }
        if (here.size() < tracked.size()) fl.movedPlayers.add(p);
        return here;
    }

    /** Acquires the POI LEAF write lock while free regions may start or run, so off-thread POI callers
     * (such as chunk IO) are already synchronized before region threads start. */
    public static void leafLock() {
        if (!Global.THREADS || !Global.mayStart()) return;
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) {
            t.leaf.write(true);
            return;
        }
        writeLock(true);
    }

    /** Acquires the POI LEAF read lock (re-entering the write lock if already held).
     * Callers that discover they must write call leafReadToWrite before mutating. */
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
        // Pause sibling cells first; readers also block writers.
        if (LEAF.getReadHoldCount() == 0) cellHold(rustcore.region.Why.POI);
        LEAF_READ.lock();
    }

    /** Releases the LEAF read lock and acquires the write lock before a call mutates POI data. */
    public static void leafReadToWrite() {
        if (!Global.THREADS || !Global.mayStart()) return;
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) {
            t.leaf.readToWrite();
            return;
        }
        if (LEAF_WRITE.isHeldByCurrentThread()) return;
        if (LEAF.getReadHoldCount() > 0) LEAF_READ.unlock();
        writeLock(false);
    }

    private static void writeLock(boolean hold) {
        if (!LEAF_WRITE.isHeldByCurrentThread()) {
            int reads = LEAF.getReadHoldCount();
            if (reads > 0) {
                // Cannot upgrade a read lock directly; release reads, acquire write, then re-acquire reads.
                if (LEAF_UPGRADES.getAndIncrement() == 0) LOG.warn("[free] LEAF: a POI change inside a POI read; the read lock is given back for it", new IllegalStateException("LEAF read -> write"));
                for (int i = 0; i < reads; i++) LEAF_READ.unlock();
                LEAF_WRITE.lock();
                for (int i = 0; i < reads; i++) LEAF_READ.lock();
                if (Isolate.ON && Thread.currentThread() instanceof RegionThread t) t.markWide();
                return;
            }
            // Pause sibling cells before locking so a cell blocked on LEAF cannot deadlock.
            if (hold) cellHold(rustcore.region.Why.POI);
        }
        LEAF_WRITE.lock();
        if (Isolate.ON && Thread.currentThread() instanceof RegionThread t) t.markWide();
    }

    /** Releases the current thread's LEAF write or read lock (ungated so paired unlocks always run). */
    public static void leafUnlock() {
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) {
            t.leaf.unlock();
            return;
        }
        if (LEAF_WRITE.isHeldByCurrentThread()) LEAF_WRITE.unlock();
        else if (LEAF.getReadHoldCount() > 0) LEAF_READ.unlock();
    }

    /** True if this thread holds the LEAF write lock (used to detect partial POI writes on failure). */
    public static boolean leafHeld() {
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) return t.leaf.held();
        return LEAF_WRITE.isHeldByCurrentThread();
    }

    public static boolean leafHeldAny() {
        if (LEAF_DEPTH && Thread.currentThread() instanceof RegionThread t) return t.leaf.heldAny();
        return LEAF_WRITE.isHeldByCurrentThread() || LEAF.getReadHoldCount() > 0;
    }

    /** Releases any LEAF locks leaked by an exception at unit end. */
    static void leafRelease(RegionThread t) {
        if (LEAF_DEPTH) {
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

    /** True if PoiManager's village tracker has no queued updates, so sectionsToVillage is read-only. */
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

    /** True if the Lithium-family column index already contains this column, making lookup read-only. */
    public static boolean columnLoaded(Object storage, int x, int z) {
        java.lang.invoke.MethodHandle get = PoiFields.COLUMNS;
        if (get == null) return false;
        try {
            return (Object) get.invokeExact(storage) instanceof it.unimi.dsi.fastutil.longs.Long2ObjectMap<?> m && m.get(ChunkPos.asLong(x, z)) != null;
        } catch (Throwable e) {
            return false;
        }
    }

    /** Verifies sectionsToVillage still holds LEAF on return; logs once if unbalanced. */
    public static void leafCheckHeld() {
        if (!Global.threadsOn() || leafHeldAny()) return;
        if (LEAF_LOST.getAndIncrement() == 0) LOG.warn("[free] LEAF: sectionsToVillage returns without the lock it took", new IllegalStateException("LEAF lost"));
    }

    /** Reflectively resolves POI tracker and column-index fields; null falls back to write locking. */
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
