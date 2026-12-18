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
import net.minecraft.world.ticks.LevelTicks;

/** Per-region game state (scheduled ticks, entities, block events, block entities, RNG, and trackers).
 * Accessed only by the thread currently holding the region. */
public final class RegionData {
    Object modWire;
    final java.util.Map<String, Object> modScratch = new java.util.HashMap<>();
    static volatile Thread serverThread;
    static RegionData serverOwn;

    /** Returns the region currently being ticked by the calling thread, or null. */
    public static RegionData current() {
        Thread t = Thread.currentThread();
        if (t == serverThread) return serverOwn;
        return t instanceof RegionThread r ? r.data : null;
    }

    /** Returns this region's redstone torch toggle history during a region tick of level, or null. */
    public static List<net.minecraft.world.level.block.RedstoneTorchBlock.Toggle> toggles(Object level) {
        RegionData d = current();
        return d != null && d.fl.level == level ? d.toggles : null;
    }

    /** Monotonic tick clock for redstone torch burnout during a region tick; avoids jumps when
     * a region falls behind so vanilla 8-in-60 burnout matches. */
    public static long toggleTime(net.minecraft.world.level.Level level) {
        RegionData d = current();
        return d != null && d.fl.level == level ? d.region.clock().tickTime() : level.getGameTime();
    }


    /** Monotonic tick serial so entities can tell whether this tick already ran them. */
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
    final CollectingNeighborUpdater neighbors;
    /** RedstoneTorchBlock's toggle history of this region in time order, on its tick clock (in VOID on the shared clock). */
    final List<net.minecraft.world.level.block.RedstoneTorchBlock.Toggle> toggles = new ArrayList<>();
    // Fixed seed for reproducible clock spread across runs.
    final SplittableRandom u = new SplittableRandom(0x5eed_c10cL);
    long lastInhabited;
    /** Mob cap state from this region's last chunk pass, merged into the level during the window. */
    net.minecraft.world.level.NaturalSpawner.SpawnState spawnState;
    java.util.Map<Object, Object> precooked;
    int iceAndSnow;
    final List<Object> tracked = new ArrayList<>();
    // Server-thread window cursor: reuse the unchanged prefix and order of each list.
    int trackerWrite, countWrite, capWrite;
    final List<net.minecraft.world.entity.Entity> counted = new ArrayList<>();
    /** Filtered entity list excluding no-tick chunks for mob caps; null when unfiltered. */
    List<net.minecraft.world.entity.Entity> capCounted;
    int countedAt = Integer.MIN_VALUE;
    int phase = Integer.MIN_VALUE;
    int ranAt = Integer.MIN_VALUE;

    // Published by the window (regions parked): tick-eligible chunks and near-player count.
    volatile it.unimi.dsi.fastutil.longs.LongOpenHashSet eligible = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    volatile int nearChunks;
    /** The set {@link #eligible} replaced in the last window, which the next window clears and fills (Server thread, regions parked). */
    it.unimi.dsi.fastutil.longs.LongOpenHashSet eligibleSpare;
    String watchPhase;
    Object watchAt;
    /** Progress counter written by the ticking thread so the Server thread can tell slow from hung. */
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
    final rustcore.region.FreeCells.Tally cellTally = rustcore.region.FreeCells.ON && Global.THREADS ? new rustcore.region.FreeCells.Tally() : null;
    /** Double-buffered chunk snapshot published during the window; null until the first window. */
    volatile ChunkSnap chunkSnap;
    ChunkSnap snapSpare;
    /** RegionTick.chunks: the list of this tick's ticking chunks and its entries, kept between ticks (as Lithium's alloc.chunk_ticking). */
    final ArrayList<RegionTick.Ticking> tickingList = new ArrayList<>(), candidates = new ArrayList<>();
    RegionTick.Ticking[] tickingPool = new RegionTick.Ticking[0];
    /** Deferred tick-map writes from non-owning threads, drained by whoever holds the region. */
    final TickMail<RegionTicks.Mail> tickMail = new TickMail<>();

    RegionData(FreeLevel fl, Region region) {
        this.fl = fl;
        this.region = region;
        blockTicks = new LevelTicks<>(fl.tickCheck);
        fluidTicks = new LevelTicks<>(fl.tickCheck);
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
