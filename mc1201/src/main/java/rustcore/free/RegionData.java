package rustcore.free;

import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import net.minecraft.world.level.redstone.NeighborUpdater;
import net.minecraft.world.ticks.LevelTicks;

/** Per-region game state (ticks, entities, block events, block entities, random, neighbor updater, trackers).
 * Touched only by the thread permitted to access the region; always the Server thread in turn mode. */
public final class RegionData {
    Object modWire;
    final java.util.Map<String, Object> modScratch = new java.util.HashMap<>();
    static volatile Thread serverThread;
    static RegionData serverOwn;

    /** Returns the region currently ticked by the calling thread, or null. */
    public static RegionData current() {
        Thread t = Thread.currentThread();
        if (t == serverThread) return serverOwn;
        return t instanceof RegionThread r ? r.data : null;
    }

    /** Per-region redstone torch toggle history during a region tick, or null outside region ticks. */
    public static List<net.minecraft.world.level.block.RedstoneTorchBlock.Toggle> toggles(Object level) {
        RegionData d = current();
        return d != null && d.fl.level == level ? d.toggles : null;
    }

    /** Monotonic region tick time for torch toggle burnout (never jumps when behind, matching vanilla's
     * 8-in-60 rule); falls back to level.getGameTime() outside region ticks. */
    public static long toggleTime(net.minecraft.world.level.Level level) {
        RegionData d = current();
        return d != null && d.fl.level == level ? d.region.clock().tickTime() : level.getGameTime();
    }


    static final java.util.concurrent.atomic.AtomicInteger SERIALS = new java.util.concurrent.atomic.AtomicInteger();

    final FreeLevel fl;
    final Region region;
    final LevelTicks<Block> blockTicks;
    final LevelTicks<Fluid> fluidTicks;
    final Ents ents = new Ents();
    final ObjectLinkedOpenHashSet<BlockEventData> events = new ObjectLinkedOpenHashSet<>();
    final List<BlockEventData> eventsAgain = new ArrayList<>(64);
    final List<TickingBlockEntity> tickers = new ArrayList<>(), pendingTickers = new ArrayList<>();
    final ArrayList<BlockEntity> fresh = new ArrayList<>(), pendingFresh = new ArrayList<>();
    boolean tickingBlockEntities;
    boolean handlingTick;
    final RandomSource random = RandomSource.create();
    final NeighborUpdater neighbors;
    /** Redstone torch toggle history on the region's tick clock (shared clock in VOID). */
    final List<net.minecraft.world.level.block.RedstoneTorchBlock.Toggle> toggles = new ArrayList<>();
    // Fixed seed so runs produce deterministic clock spread.
    final SplittableRandom u = new SplittableRandom(0x5eed_c10cL);
    long lastInhabited;
    net.minecraft.world.level.NaturalSpawner.SpawnState spawnState;
    java.util.Map<Object, Object> precooked;
    int iceAndSnow;
    final List<Object> tracked = new ArrayList<>();
    /** Write cursors used only by the Server thread during window/turn preparation. */
    int trackerWrite, countWrite, capWrite;
    final List<net.minecraft.world.entity.Entity> counted = new ArrayList<>();
    List<net.minecraft.world.entity.Entity> capCounted;
    int countedAt = Integer.MIN_VALUE;
    int phase = Integer.MIN_VALUE;
    int ranAt = Integer.MIN_VALUE;

    // Published by the window while all regions are parked: eligible chunks and near-player count.
    // Region mob-cap queries rely on windows draining the spawn-distance tracker so runAllUpdates only reads.
    volatile it.unimi.dsi.fastutil.longs.LongOpenHashSet eligible = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    volatile int nearChunks;
    int nearNext;
    /** Last tick-boundary upkeep timestamp (ns); Server thread only. */
    long upkeepAt = System.nanoTime();
    /** Current tick start time (ns), or 0 when idle; written by ticking thread, read by Server. */
    volatile long tickBegan;
    /** Running mean tick duration (ns) excluding window STOP waits; updated under scheduler lock. */
    volatile long ownMean;
    it.unimi.dsi.fastutil.longs.LongOpenHashSet eligibleSpare;
    String watchPhase;
    Object watchAt;
    long watchSteps;
    final java.util.concurrent.atomic.LongAdder cellSteps = new java.util.concurrent.atomic.LongAdder();
    volatile int trap, trapMs;
    int serial;
    // Scheduler state, guarded by the scheduler lock.
    long ideal;
    int lockTicks;
    boolean claimed, known, behindNow;
    RegionThread last;
    long threadsUsed;
    int dropped, late;
    long longest;

    long nanos;
    int ticks, chunks, entities, transfersBefore, transfersAfter, again;
    int lastChunks;
    // Per-report metrics written by the ticking thread and read/reset during the window.
    int repTicks;
    long repNanos, repThreads;
    long repCpu, repCpuWall;
    long[] repLog = new long[256];
    int repLogN;
    final int[] repHist = RegionReport.ON ? new int[RegionReport.HIST] : null;
    long repMaxTick;
    final long[] repWait = RegionReport.ON ? new long[RegionReport.WAITS] : null;
    final long[] repItemMax = RegionReport.ON ? new long[RegionReport.ITEMS] : null;
    final String[] repItemWhat = RegionReport.ON ? new String[RegionReport.ITEMS] : null;
    final long[] repItemMaxAt = RegionReport.ON ? new long[RegionReport.ITEMS * 2] : null;
    final int[] repItemN = RegionReport.ON ? new int[RegionReport.ITEMS] : null;
    final int[] repItemOver = RegionReport.ON ? new int[RegionReport.ITEMS * 3] : null;
    final int[] repItemHist = RegionReport.ON ? new int[RegionReport.ITEMS * RegionReport.ITEM_HIST] : null;
    long[] repSlow = RegionReport.ON ? new long[64] : null;
    byte[] repSlowKind = RegionReport.ON ? new byte[32] : null;
    int repSlowN, repSlowLost;
    int repYields, repYieldStop, repYieldEnter, repYieldStep;
    long repYieldNs, repYieldMax;
    // Behind-schedule counters, guarded by the scheduler lock.
    int repBehindLong, repBehindLate, repExcused;
    volatile long repParkAsk, repParkedAt;
    volatile long repShadowAsk;
    final rustcore.region.FreeCells.Tally cellTally = rustcore.region.FreeCells.ON && Global.THREADS ? new rustcore.region.FreeCells.Tally() : null;
    /** Double-buffered chunk eligibility snapshot published with eligible in the window. */
    volatile ChunkSnap chunkSnap;
    ChunkSnap snapSpare;
    final ArrayList<RegionTick.Ticking> tickingList = new ArrayList<>();
    RegionTick.Ticking[] tickingPool = new RegionTick.Ticking[0];
    /** Deferred tick-map writes from non-owning threads, drained by whoever holds the region. */
    final TickMail<RegionTicks.Mail> tickMail = new TickMail<>();

    RegionData(FreeLevel fl, Region region) {
        this.fl = fl;
        this.region = region;
        blockTicks = new LevelTicks<>(fl.tickCheck, fl.level.getProfilerSupplier());
        fluidTicks = new LevelTicks<>(fl.tickCheck, fl.level.getProfilerSupplier());
        neighbors = new CollectingNeighborUpdater(fl.level, fl.level.getServer().getMaxChainedNeighborUpdates());
        lastInhabited = region.clock().shown();
    }

    public boolean handlingTick() {
        return handlingTick;
    }

    public long shown() {
        return region.clock().shown();
    }

    public int count() {
        return region.clock().count();
    }

    @Override
    public String toString() {
        return region.toString();
    }
}
