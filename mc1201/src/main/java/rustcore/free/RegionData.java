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

/**
 * The game's data of one region: scheduled ticks, entity list, block events, block entity tickers and
 * fresh block entities, handlingTick, the ticking flag of block entities, random, neighbour updater, inhabited-time stamp, and the
 * tracker entries of this tick. Touched only by whoever may touch the region; in mode turn that is always the Server thread.
 */
public final class RegionData {
    Object modWire;
    final java.util.Map<String, Object> modScratch = new java.util.HashMap<>();
    static volatile Thread serverThread;
    /** The region whose tick the Server thread runs now; null outside region ticks. */
    static RegionData serverOwn;

    /** The region the calling thread ticks now, or null. One thread compare and one static read; a type test on pool threads. */
    public static RegionData current() {
        Thread t = Thread.currentThread();
        if (t == serverThread) return serverOwn;
        return t instanceof RegionThread r ? r.data : null;
    }

    /**
     * rustcore.mixin.free.TorchMixin: during a region tick of this level, that region's redstone torch toggle history, in place of
     * RedstoneTorchBlock.RECENT_TOGGLES; null outside region ticks, which keep the original map.
     */
    public static List<net.minecraft.world.level.block.RedstoneTorchBlock.Toggle> toggles(Object level) {
        RegionData d = current();
        return d != null && d.fl.level == level ? d.toggles : null;
    }

    /**
     * TorchMixin: the time torch toggles are stamped and pruned on. During a region tick of this level it is the region's private tick
     * clock, which like the original game time goes +1 per tick of this land and never jumps (shown() jumps when the region falls behind,
     * which would change the 8-in-60 burnout). Anywhere else it is the original call.
     */
    public static long toggleTime(net.minecraft.world.level.Level level) {
        RegionData d = current();
        return d != null && d.fl.level == level ? d.region.clock().tickTime() : level.getGameTime();
    }


    /** Numbers every region tick in free mode, so an entity can tell whether this tick already ran it. */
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
    /**
     * RedstoneTorchBlock's toggle history of this region, in time order, on this region's tick clock (tickTime); in VOID, which never ticks, on the

     * shared clock (FreeLevel.toggleNow).
     */
    final List<net.minecraft.world.level.block.RedstoneTorchBlock.Toggle> toggles = new ArrayList<>();
    // Fixed seed: the same run gives the same clock spread (an unseeded one made free runs differ after a time jump).
    final SplittableRandom u = new SplittableRandom(0x5eed_c10cL);
    long lastInhabited;
    /** The mob cap state of this region's last chunk part (region thread), summed into the level's lastSpawnState by the window. */
    net.minecraft.world.level.NaturalSpawner.SpawnState spawnState;
    /** Carpet's precookedMobs of this region (Carpet.RegionMap), made at first use; region thread only. */
    java.util.Map<Object, Object> precooked;
    /** ServerCore's ice-and-snow counter of this region (ChunkTickCompat.iceGet); its chunk part resets it before the first tickChunk. */
    int iceAndSnow;
    /** ChunkMap.TrackedEntity objects owned at the start of this phase. */
    final List<Object> tracked = new ArrayList<>();
    /** All loaded entities standing on this region at the start of the phase (the original counts level.getAllEntities() for the mob cap). */
    final List<net.minecraft.world.entity.Entity> counted = new ArrayList<>();
    /** {@link #counted} without the entities of C2ME's no-tick-only chunks, for the mob cap; null when nothing is left out. */
    List<net.minecraft.world.entity.Entity> capCounted;
    /** Server tick for which {@link #counted} was filled. */
    int countedAt = Integer.MIN_VALUE;
    /** Server tick of the last phase in which this region ticked. */
    int phase = Integer.MIN_VALUE;
    /** Server tick of the last phase in which this region really ran its tick (phase is also set when it was parked); see RegionTick.entities. */
    int ranAt = Integer.MIN_VALUE;

    // Free mode. Published by the window (all regions parked): which own chunks may tick (a player close enough for spawning, or forced
    // ticks), and how many have a player close enough. Regions do not ask hasPlayersNearby for this. They still reach it through the
    // mob cap (NaturalSpawner -> LocalMobCapCalculator.getPlayersNear -> ChunkMap.getPlayersCloseForSpawning), which is safe only because
    // every window leaves the level's spawn-distance tracker with no queued update (FreeLevel.quietSpawnTracker), so that their
    // runAllUpdates only reads.
    volatile it.unimi.dsi.fastutil.longs.LongOpenHashSet eligible = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    volatile int nearChunks;
    /** {@link #nearChunks} as counted in this window, before it is published (only parked regions get it). Server thread. */
    int nearNext;
    /**
     * When this region last had its tick-boundary upkeep (System.nanoTime; a window in which it was parked: mail, land changes,
     * mob cap count, eligible chunks, reseed). A region stopped mid-tick in window after window gets an owed park once this is older than
     * -Druby.free.owedParkMs. Server thread.
     */
    long upkeepAt = System.nanoTime();
    /**
     * StopRule: when this region's current tick began (System.nanoTime), 0 while it is not in a tick. Written by the
     * ticking thread after beginTick and before endTick; read by the Server thread while the window waits.
     */
    volatile long tickBegan;
    /**
     * StopRule: the running mean of this region's tick time, ns: wall time without the waits the window STOP caused
     * (Ctx.windowHeldNs). Scheduler.done, under its lock; read by the Server thread.
     */
    volatile long ownMean;
    /** The set {@link #eligible} replaced in the last window, which the next window clears and fills (Server thread, regions parked). */
    it.unimi.dsi.fastutil.longs.LongOpenHashSet eligibleSpare;
    /** WATCHDOG: the phase of this region's tick and what it is on; opaque stores by the ticking thread, read by RegionWatchdog. */
    String watchPhase;
    Object watchAt;
    /**
     * How many entities, block entities, chunks and block events this region's ticks have run (RegionWatchdog.at), an opaque
     * counter of the ticking thread; the Server thread reads it to tell a slow region from a hung one while it waits for the park.
     */
    long watchSteps;
    /** entities run in cells (several threads), counted apart from watchSteps. */
    final java.util.concurrent.atomic.LongAdder cellSteps = new java.util.concurrent.atomic.LongAdder();
    /** SelfTest (-Druby.free.selftest=on): a trap armed by command, sprung by this region's next entity phase. */
    volatile int trap, trapMs;
    /** The number of the tick that runs now (see SERIALS). */
    int serial;
    // Scheduler state, under the scheduler's lock.
    long ideal;
    /** Scheduler.lockstep: ticks this region may still run before the next window (under the scheduler's lock). */
    int lockTicks;
    boolean claimed, known, behindNow;
    /** Scheduler.HOME: the pool thread that ran this region's last tick (under the scheduler's lock). */
    RegionThread last;
    // Scheduler statistics, summed until the next report.
    long threadsUsed;
    int dropped, late;
    long longest;

    // Statistics, summed until the next report.
    long nanos;
    int ticks, chunks, entities, transfersBefore, transfersAfter, again;
    int lastChunks;
    // -Druby.report=on (RegionReport): written by the thread that ticks the region, read and reset in the window.
    int repTicks;
    long repNanos, repThreads;
    /** RegionReport with the CPU column: sum of the thread CPU ns of the ticks since the last report (ticks the JVM measured), and their wall ns. */
    long repCpu, repCpuWall;
    /** RegionReport: (end nanos, tick nanos) pairs of the ticks since the last report, for the per-tick file. */
    long[] repLog = new long[256];
    int repLogN;
    /**
     * -Druby.report=on only: tick wall times by whole milliseconds (the last slot counts every tick of
     * {@code REP_HIST - 1} ms or more), for the p95 of the 30 s line. Written by the ticking thread like the other rep fields.
     */
    final int[] repHist = RegionReport.ON ? new int[RegionReport.HIST] : null;
    long repMaxTick;
    /**
     * Gate waits inside this region's ticks since the last report, ns: by Gate.Kind, then OWN by cause (Ctx.ownWhyNs order).
     * Written by the ticking thread; only with the report on.
     */
    final long[] repWait = RegionReport.ON ? new long[RegionReport.WAITS] : null;
    /** The longest single item per phase of the region tick (RegionReport.ITEM_*), ns, and what it was; report on only. */
    final long[] repItemMax = RegionReport.ON ? new long[RegionReport.ITEMS] : null;
    final String[] repItemWhat = RegionReport.ON ? new String[RegionReport.ITEMS] : null;
    /** When the longest item per kind ran (start, end nanoTime pairs), so the report can tell whether a GC pause fell into it. */
    final long[] repItemMaxAt = RegionReport.ON ? new long[RegionReport.ITEMS * 2] : null;
    /** Items per kind, items over 1, 5 and 20 ms per kind (three per kind), and a log histogram per kind for the p99. */
    final int[] repItemN = RegionReport.ON ? new int[RegionReport.ITEMS] : null;
    final int[] repItemOver = RegionReport.ON ? new int[RegionReport.ITEMS * 3] : null;
    final int[] repItemHist = RegionReport.ON ? new int[RegionReport.ITEMS * RegionReport.ITEM_HIST] : null;
    /**
     * Items over 5 ms (start, end nanoTime pairs) and their kinds, checked against the GC pauses at report time
     * (GcWatch: the pause notifications come late, on another thread, so the check waits for the report). At most RegionReport.SLOW_MAX
     * per period; repSlowLost counts the rest.
     */
    long[] repSlow = RegionReport.ON ? new long[64] : null;
    byte[] repSlowKind = RegionReport.ON ? new byte[32] : null;
    int repSlowN, repSlowLost;
    /** Item yields of this region's ticks (-Druby.report=on), by what wanted the region (Gate.WANT_* bits), and the time they waited. */
    int repYields, repYieldStop, repYieldEnter, repYieldStep;
    long repYieldNs, repYieldMax;
    // Under the scheduler's lock, report on only: why the region was marked behind (tick too long, started late), and ticks that
    // were excused (longer than 50 ms only by their gate waits).
    int repBehindLong, repBehindLate, repExcused;
    /** Shadow audit (report on, written inside the tick before endTick): the window park (Global's ask time) this region's tick ended parked for, and when. */
    volatile long repParkAsk, repParkedAt;
    /** Shadow audit: the window park in which a tick of this region was already running at the ask and still at the grace (ask + 5 ms). */
    volatile long repShadowAsk;
    /** -Druby.cells=on in mode free: the sums of the cells of this region (rustcore.region.FreeCells); null otherwise. Region thread only. */
    final rustcore.region.FreeCells.Tally cellTally = rustcore.region.FreeCells.ON && Global.THREADS ? new rustcore.region.FreeCells.Tally() : null;
    /**
     * The holders and eligibility bits FreeLevel.eligible() read in the window, in RegionTick.chunks' walk order (published with
     * {@link #eligible}); {@link #snapSpare} is the other copy, which the next window fills. Null until the first window.
     */
    volatile ChunkSnap chunkSnap;
    ChunkSnap snapSpare;
    /** RegionTick.chunks: the list of this tick's ticking chunks and its entries, kept between ticks (as Lithium's alloc.chunk_ticking). */
    final ArrayList<RegionTick.Ticking> tickingList = new ArrayList<>();
    RegionTick.Ticking[] tickingPool = new RegionTick.Ticking[0];
    /**
     * fix: writes into this region's tick maps from threads that may not touch it now, applied by whoever holds it (RegionTicks: at
     * the start of the blockTicks and fluidTicks units, before its own tick writes and reads, in the window, at land changes and retirement).
     */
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
