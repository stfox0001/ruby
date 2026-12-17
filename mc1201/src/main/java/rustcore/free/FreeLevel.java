package rustcore.free;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArraySet;
import it.unimi.dsi.fastutil.longs.LongPredicate;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.redstone.NeighborUpdater;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;
import rustcore.mixin.free.ChunkCacheAccess;
import rustcore.mixin.free.TorchToggleAccess;

/**
 * The regions of one level in the game (mode turn). Owns the model's Land, its clock and gate, the forwarding
 * objects put into the level's fields, and the map from section to region data. Land follows the chunks: a section (4x4 chunks) has
 * land while at least one of its chunks is loaded at FULL (LevelChunk.setLoaded(true) until ServerLevel.unload).
 *
 * <p>Land changes that happen inside a region tick (a chunk loaded by a mob, for example) wait until that tick ends; until then what
 * belongs to the section goes to VOID and moves with the land afterwards. All of this runs on the Server thread.
 */
public final class FreeLevel implements Land.Moves {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int ADD = LandQueue.ADD, REMOVE = LandQueue.REMOVE;

    /** The server tick of the phase that runs now (the real count); entities remember it when ticked. */
    public static volatile int tickNow;
    /**
     * The audit of double ticks, per level, so each is reported once, in its own level: Entity.tick called twice in
     * one tick (one region tick on a region thread) with the same vehicle at both ticks, or none at both; the last such entity.
     */
    final java.util.concurrent.atomic.LongAdder doubles = new java.util.concurrent.atomic.LongAdder();
    volatile String lastDouble = "";
    /**
     * Twice in one tick with a mount or a dismount between the two ticks. The original does this too, so it is no fault: a vehicle that
     * takes a rider in its own tick (Boat.tick and AbstractMinecart.tick call startRiding) then ticks it as its passenger
     * (ServerLevel.tickNonPassenger), although the entity loop ticked that rider earlier in the same tick; and a rider that leaves its
     * vehicle during the vehicle's tick (under water: LivingEntity.baseTick) is ticked again when the loop reaches it. Counted, not
     * audited; FreeCheck logs the count at debug.
     */
    final java.util.concurrent.atomic.LongAdder remounts = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.AtomicBoolean DOUBLE_STACK = new java.util.concurrent.atomic.AtomicBoolean();

    /** From Entity.tick HEAD (rustcore.mixin.free.EntityMixin): the entity was ticked already in this tick. */
    public static void doubleTick(Entity e, boolean remounted) {
        FreeLevel fl = of(e.level());
        if (fl == null) return;
        if (remounted) {
            fl.remounts.increment();
            return;
        }
        fl.doubles.increment();
        Entity v = e.getVehicle();
        String what = e + " on " + Thread.currentThread().getName() + (v == null ? ", riding nothing at both ticks" : ", riding " + v + " at both ticks");
        fl.lastDouble = what;
        // The first one with its stack: which call ticked it the second time.
        if (DOUBLE_STACK.compareAndSet(false, true)) LOG.error("[free] AUDIT entity ticked twice in one tick, the second time here (logged once): {}", what, new Throwable("second tick"));
        if (RuntimeDetect.ON) RuntimeDetect.onDoubleTick(e, fl);
    }

    public final ServerLevel level;
    final MinecraftServer server;
    final LongPredicate tickCheck;
    final Gate gate;
    /** The server's loop, gate and steps, shared by all levels. */
    final Global global;
    final Land land;
    final Clock clock;
    public final RegionTicks<Block> blockTicks;
    public final RegionTicks<Fluid> fluidTicks;
    public final RegionTickList tickList;
    final RegionData VOID;
    public final RegionRandom random;
    public final RegionNeighbors neighbors;
    /** Section to region; replaced as a whole after each land change, so a reader never sees half of one. Absent means VOID. */
    private volatile Long2ObjectOpenHashMap<RegionData> owners = new Long2ObjectOpenHashMap<>();
    /** Section to the positions of its loaded chunks. Server thread only. */
    final Long2ObjectOpenHashMap<LongArrayList> chunks = new Long2ObjectOpenHashMap<>();
    /** A copy of {@link #chunks} for the region threads, published by the window. */
    volatile Long2ObjectOpenHashMap<long[]> chunksView = new Long2ObjectOpenHashMap<>();
    private boolean chunksChanged;
    /** Double-buffered ticking range snapshot published to DistanceManager in each window. */
    private it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap tickingSnapActive;
    private it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap tickingSnapSpare;
    /** The TickingRangeSnap.Version of the last snapshot, and whether the loaded chunks changed since. */
    private long tickingSnapVersion = -1;
    private boolean tickingSnapKeysChanged = true;
    /** Players whose tracker entry changed section in a region tick; shown to all entries in the window. */
    final java.util.concurrent.ConcurrentLinkedQueue<net.minecraft.server.level.ServerPlayer> movedPlayers = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /**
     * Visible entities (-Druby.cells=on): every entity of this level that became visible to searches (startTracking), or left
     * the tick lists while staying visible (stopTicking, for example into a loaded chunk that does not tick entities), since the window
     * counted the entities. A region may tick several times between two windows; its cells presence adds these to its tick list and the
     * window's count, so that an entity added in an earlier region tick to a chunk that does not tick entities is not missed.
     */
    final java.util.concurrent.ConcurrentLinkedQueue<Entity> visibleSince = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Land changes waiting for the window, in order (a window held by the STOP applies only those of parked regions, see LandQueue). */
    private final LandQueue pending = new LandQueue();
    /** The region whose tick runs now. */
    RegionData ticking;
    int stamp;
    public boolean phaseRan;
    /** Entities in all region lists, kept by RegionTickList (from several threads in free mode). */
    final java.util.concurrent.atomic.AtomicInteger listed = new java.util.concurrent.atomic.AtomicInteger();
    private int spins;
    /** What the level tick of this window left for the regions (the entity consumer, whether entities run), and when. */
    volatile Consumer<Entity> windowTick;
    public volatile boolean windowEntities;
    public int windowStamp = Integer.MIN_VALUE;
    final FreeCheck check;

    /** Pinning: when the pinned boxes were last looked at (server tick), and what they were. */
    private int pinsAt;
    private boolean pinsLooked;
    private long[] pinSignature = new long[0];
    private Pins pinsNow = Pins.NONE;
    /** Pinning with cells off: the pinned sections whose entities never go into a cell wave; null when none. Set in the window. */
    volatile Pins cellPins;

    // Counters.
    public long chunkLoads, chunkUnloads, falseLoads;
    long landOps, deferredOps, phases, regionTicks, phaseNanos;
    long transfers;
    int transfersThisPhase;

    public FreeLevel(ServerLevel level, LongPredicate tickCheck, NeighborUpdater originalNeighbors) {
        this.level = level;
        this.server = level.getServer();
        this.tickCheck = tickCheck;
        RegionData.serverThread = Thread.currentThread();
        global = Global.of(server);
        gate = global.gate;
        clock = new Clock(level.getLevelData().getGameTime(), server.getTickCount());
        land = new Land(gate, clock, () -> {
            if (++spins > 10_000) throw new IllegalStateException("mode turn: a region did not park for a land change");
        });
        VOID = new RegionData(this, land.VOID);
        land.VOID.game = VOID;
        land.moves = this;
        // Lockstep: the level keeps one region, so its ticks walk the original order (Land.single, Lockstep.oneRegion).
        land.single = Lockstep.oneRegion();
        blockTicks = new RegionTicks<>(this, true, tickCheck, level.getProfilerSupplier());
        fluidTicks = new RegionTicks<>(this, false, tickCheck, level.getProfilerSupplier());
        tickList = new RegionTickList(this);
        // A level made while the verdict was pending got the passthrough ones already (passthrough); they are kept, not wrapped twice.
        random = level.random instanceof RegionRandom r && r.level == level ? r : new RegionRandom(level.random, level);
        neighbors = originalNeighbors instanceof RegionNeighbors n && n.level == level ? n : new RegionNeighbors(originalNeighbors, level);
        check = new FreeCheck(this);
        LOG.info("[free] {}: regions in mode {}", level.dimension().location(), Free.MODE);
    }

    /**
     * A level made while the mod scan has no verdict yet (rustcore.free.Global, late install): the region random and neighbour updater go
     * into its fields at once, before Forge's LevelEvent.Load and other mods can keep the original objects. Without regions both pass every
     * call to the original, so the level runs as before; when regions start, FreeLevel keeps these objects.
     *
     * <p>The passthrough window: from here until the verdict, Level.random and neighborUpdater are rustcore classes (RegionRandom,
     * RegionNeighbors), not LegacyRandomSource / CollectingNeighborUpdater. Every draw and call goes to the original object in the same
     * order, so gameplay is the same; but a mod that tests or casts their class (for example casts neighborUpdater to
     * CollectingNeighborUpdater) sees the difference while the verdict is pending. When it refuses free regions, {@link #noPassthrough}
     * puts the originals back into the fields; a reference a mod took meanwhile (at LevelEvent.Load, for example) keeps the passthrough
     * object, which still passes every call through. For a pack that gets the verdict NO this window is the one deviation from the pure
     * server; it lasts until the static checks end (up to about a minute after Done on a rescan, much shorter on a scan cache hit).
     */
    public static void passthrough(ServerLevel level) {
        rustcore.mixin.free.FreeLevelAccess a = (rustcore.mixin.free.FreeLevelAccess) level;
        if (!(level.random instanceof RegionRandom)) a.rustcore$setRandom(new RegionRandom(level.random, level));
        NeighborUpdater n = a.rustcore$neighbors();
        if (!(n instanceof RegionNeighbors)) a.rustcore$setNeighbors(new RegionNeighbors(n, level));
    }

    /** Free regions will not start in this run: a level that got the passthrough objects gets its originals back. */
    public static void noPassthrough(ServerLevel level) {
        if (of(level) != null) return;
        rustcore.mixin.free.FreeLevelAccess a = (rustcore.mixin.free.FreeLevelAccess) level;
        if (level.random instanceof RegionRandom r && r.level == level) a.rustcore$setRandom(r.before);
        if (a.rustcore$neighbors() instanceof RegionNeighbors n && n.level == level) a.rustcore$setNeighbors(n.before);
    }

    /** When the level is made: safe replacements for the maps that region threads share. */
    public void installSafeMaps() {
        SafeMaps.install(level);
        broadcastSet = SafeMaps.broadcastSet(level);
        publishTickingRange();
    }

    /**
     * Publishes a lock-free snapshot of DistanceManager's block- and entity-ticking ranges for all loaded chunks.
     * Runs on the Server thread while regions are parked (or before they start), so the double-buffered spare map
     * is never read concurrently while being rebuilt.
     */
    void publishTickingRange() {
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        if (!(dm instanceof TickingRangeSnap target)) return;
        // Rebuild only when a ticking level or the loaded chunks changed since the last snapshot. The version covers the trackers whose
        // writes are known (vanilla TickingTracker, C2ME's NoOPTickingMap through the chunk holders); any other tracker rebuilds every window.
        long version = TickingRangeSnap.Version.value;
        Class<?> tracker = ((rustcore.mixin.free.DistanceAccess) dm).rustcore$tickingTracker().getClass();
        boolean known = tracker == net.minecraft.server.level.TickingTracker.class || tracker.getName().equals("com.ishland.c2me.notickvd.common.NoOPTickingMap");
        if (known && tickingSnapActive != null && !tickingSnapKeysChanged && version == tickingSnapVersion) return;
        tickingSnapKeysChanged = false;
        tickingSnapVersion = version;
        it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap next = tickingSnapSpare;
        if (next == null) {
            next = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap(Math.max(64, chunks.size() * 4));
        } else {
            next.clear();
        }
        for (LongArrayList l : chunks.values()) {
            long[] a = l.elements();
            for (int i = 0, size = l.size(); i < size; i++) {
                long pos = a[i];
                byte flags = 0;
                if (dm.inBlockTickingRange(pos)) flags |= TickingRangeSnap.BLOCK_TICKING;
                if (dm.inEntityTickingRange(pos)) flags |= TickingRangeSnap.ENTITY_TICKING;
                if (flags != 0) next.put(pos, flags);
            }
        }
        next.trim(Math.max(64, next.size() * 2));
        tickingSnapSpare = tickingSnapActive;
        tickingSnapActive = next;
        target.rustcore$setTickingSnap(next);
    }

    /** ServerCore's broadcast set of this level, made safe by SafeMaps; null without ServerCore. Cleared in every window. */
    private java.util.Set<?> broadcastSet;
    /** Carpet: this level's /spawn tracking cycle (local_spawns, first_chunk_marker) and its game time; Server thread, or a region holding the STOP. */
    java.util.HashMap<Object, Object> carpetLocal;
    java.util.HashSet<Object> carpetFirst;
    long carpetTime;

    public static FreeLevel of(Object level) {
        return level instanceof FreeHolder h ? h.rustcore$free() : null;
    }

    /** Visible entities, from the entity manager hooks (rustcore.mixin.cells.VisibleMixin), on any thread. */
    public static void becameVisible(Object entity) {
        if (!(entity instanceof Entity e) || e.isRemoved()) return;
        FreeLevel fl = of(e.level());
        if (fl != null && !fl.synchronizedTicks()) fl.visibleSince.add(e);
    }

    // Positions.

    public static long sectionOfChunk(int cx, int cz) {
        return Land.key(cx >> 2, cz >> 2);
    }

    public static long sectionOfBlock(int x, int z) {
        return Land.key(x >> 6, z >> 6);
    }

    public RegionData zoneAt(int x, int z) {
        RegionData d = owners.get(Land.key(x >> 6, z >> 6));
        return d != null ? d : VOID;
    }

    public RegionData zoneAt(BlockPos pos) {
        return zoneAt(pos.getX(), pos.getZ());
    }

    public RegionData zoneOfChunk(int cx, int cz) {
        RegionData d = owners.get(Land.key(cx >> 2, cz >> 2));
        return d != null ? d : VOID;
    }

    public RegionData zoneOfSection(long s) {
        RegionData d = owners.get(s);
        return d != null ? d : VOID;
    }

    RegionData zoneOf(Entity e) {
        return zoneAt(e.getBlockX(), e.getBlockZ());
    }

    static long sectionOf(Entity e) {
        return sectionOfBlock(e.getBlockX(), e.getBlockZ());
    }

    /** For LevelChunkTicks.save and unpack: the owner's tick clock instead of the passed game time. */
    public long tickTimeOf(long section) {
        return zoneOfSection(section).region.clock().tickTime();
    }

    /** VOID first, then the live regions. */
    List<RegionData> all() {
        List<Region> rs = land.regions();
        List<RegionData> out = new ArrayList<>(rs.size() + 1);
        out.add(VOID);
        for (Region r : rs) out.add((RegionData) r.game);
        return out;
    }

    Long2ObjectOpenHashMap<RegionData> owners() {
        return owners;
    }

    // Routing of what the level adds.

    /**
     * The position of a block entity ticker. A sleeping block entity of Canary / Radium / Lithium has a wrapper whose getPos() is null
     * while it sleeps; its position is then the one the wrapper was made for (TickerPos).
     */
    static BlockPos posOf(TickingBlockEntity t) {
        BlockPos p = t.getPos();
        return p == null && t instanceof TickerPos w ? w.rustcore$pos() : p;
    }

    public void addTicker(TickingBlockEntity t) {
        RegionData d = zoneAt(posOf(t));
        Threads.touch(d);
        (d.tickingBlockEntities ? d.pendingTickers : d.tickers).add(t);
    }

    public void addFresh(Collection<BlockEntity> list) {
        for (BlockEntity be : list) {
            RegionData d = zoneAt(be.getBlockPos());
            Threads.touch(d);
            (d.tickingBlockEntities ? d.pendingFresh : d.fresh).add(be);
        }
    }

    public void blockEvent(BlockEventData e) {
        RegionData d = zoneAt(e.pos());
        Threads.touch(d);
        d.events.add(e);
    }

    /** ServerLevel.isHandlingTick for a region tick of this level; null elsewhere. */
    public Boolean handlingTick() {
        RegionData d = RegionData.current();
        return d != null && d.fl == this ? d.handlingTick : null;
    }

    void transfer(Entity e, RegionData from, RegionData to) {
        Threads.touch(to);
        from.ents.remove(e);
        to.ents.add(e);
        ((FreeEntity) e).rustcore$zone(to);
        if (!synchronizedTicks()) RegionTracker.follow(this, e, from, to);
        transfers++;
        transfersThisPhase++;
    }

    // Land.

    public void chunkLoaded(LevelChunk c) {
        ChunkPos p = c.getPos();
        long s = sectionOfChunk(p.x, p.z), pos = p.toLong();
        chunkLoads++;
        LongArrayList l = chunks.get(s);
        if (l == null) chunks.put(s, l = new LongArrayList(4));
        if (l.contains(pos)) return;
        l.add(pos);
        chunksChanged = true;
        tickingSnapKeysChanged = true;
        if (l.size() == 1) op(ADD, s);
    }

    public void chunkUnloaded(LevelChunk c) {
        ChunkPos p = c.getPos();
        long s = sectionOfChunk(p.x, p.z);
        chunkUnloads++;
        LongArrayList l = chunks.get(s);
        if (l == null || !l.rem(p.toLong())) return;
        chunksChanged = true;
        tickingSnapKeysChanged = true;
        if (l.isEmpty()) {
            chunks.remove(s);
            op(REMOVE, s);
        }
    }

    boolean loaded(long chunkPos) {
        LongArrayList l = chunks.get(sectionOfChunk(ChunkPos.getX(chunkPos), ChunkPos.getZ(chunkPos)));
        return l != null && l.contains(chunkPos);
    }

    private void op(int kind, long s) {
        // Land changes only in the window, with all regions held at the end of their tick; until then what belongs to the
        // section stays in VOID (or in the region that loses it). In a window held by the STOP (landOpen, some regions stopped in
        // the middle of their tick) a change is applied now only if no older one waits and every region it involves is parked; otherwise
        // it waits in order (merge later), so a region mid-tick never gains or loses land. "No older one waits" holds in every
        // open window, not only while the STOP holds regions: after an upgrade to a full park (Global.fullParkNow) the stopped set is empty,
        // and a change applied at once would overtake older ones still queued (a queued REMOVE s drained after a newer ADD s leaves a loaded
        // chunk without land, in VOID). In a full window and in lockstep the queue is empty after windowBegin/finishTransfers, so nothing
        // changes there.
        if (ticking != null || Global.THREADS && !global.landOpen) {
            pending.add(kind, s);
            deferredOps++;
        } else if (Global.THREADS && (!pending.isEmpty() || global.stopWindow() && !global.allParked(LandQueue.involved(land, kind, s)))) {
            pending.add(kind, s);
            deferredOps++;
        } else {
            apply(kind, s);
        }
    }

    /**
     * The queued land changes, in order. In a full window (and in mode turn) all of them; in a window held by the STOP, those up to
     * the first that involves a region stopped in the middle of its tick (the rest stays queued, in order: LandQueue).
     */
    private void drain() {
        if (Global.THREADS && global.stopWindow()) pending.drain(land, global::parked, this::apply);
        else pending.drain(this::apply);
    }

    /**
     * At the end of an upgrade to a full park (Global.fullParkNow; Server thread, every region held at its tick end):
     * what windowBegin left for the stopped regions now runs in the full window's order, posted tick writes into their maps first, then
     * every queued land change, so later changes of this window apply at once again and in order.
     */
    void afterUpgrade() {
        RegionTicks.drainAll(this);
        drain();
    }

    /** The regions (stopped mid-tick) that keep queued land changes of this level back; they get an owed park. */
    java.util.Set<Region> landBlockers() {
        return pending.isEmpty() ? java.util.Set.of() : pending.blockers(land, global::parked);
    }

    /** Land changes still queued after the window. */
    int landPending() {
        return pending.size();
    }

    /**
     * After a region tick inside a phase, the land changes in order, up to the first that would merge regions on different tick
     * clocks (one has ticked in this phase, the other not yet): the moved area would tick twice or not at all. That one and all after it
     * wait for the end of the phase ({@link #runPhase}).
     */
    private void drainInPhase() {
        long[] o;
        while ((o = pending.peek()) != null && !mergesApart((int) o[0], o[1])) {
            pending.poll();
            apply((int) o[0], o[1]);
        }
    }

    /** Whether adding this section would merge regions whose clocks differ (Land.add merges all regions within JOIN or of its pin group). */
    private boolean mergesApart(int kind, long s) {
        if (kind != ADD || land.hasLand(s)) return false;
        Region first = null;
        for (Region r : land.joining(s)) {
            clock.follow(r.clock()); // GameJump: compare clocks that followed the same game time jumps
            if (first == null) first = r;
            else if (r != first && r.clock().tickTime() != first.clock().tickTime()) return true;
        }
        return false;
    }

    private void apply(int kind, long s) {
        spins = 0;
        if (kind == ADD) {
            if (!land.hasLand(s)) land.add(s);
        } else if (land.hasLand(s)) {
            land.remove(s);
        }
        publishOwners();
    }

    private void publishOwners() {
        Long2ObjectOpenHashMap<RegionData> m = new Long2ObjectOpenHashMap<>(owners.size() + 4);
        for (Region r : land.regions()) for (long sec : r.sections()) m.put(sec, (RegionData) r.game);
        owners = m;
        landOps++;
    }

    @Override
    public void created(Region r) {
        r.game = new RegionData(this, r);
    }

    @Override
    public void merged(Region survivor, Region victim) {
        // Free mode paces regions on their own and its shared time is the game's, so the victim may show a later time; never go back.
        // GameJump: both on the same game time jumps first (the core already shifted its parts; they hold no ticks here).
        clock.follow(survivor.clock());
        clock.follow(victim.clock());
        if (Global.THREADS) Clock.join(survivor.clock(), victim.clock());
        // fix: later posts to the victim go to the owner of their place (TickMail.close); move drains what came before.
        ((RegionData) victim.game).tickMail.close();
        move((RegionData) victim.game, (RegionData) survivor.game, null);
        if (rustcore.ordered.OrderedFlag.ON) {
            rustcore.ordered.Ordered.inherit(victim.game, survivor.game);
            rustcore.ordered.Ordered.retire(victim.game);
        }
    }

    @Override
    public void split(Region from, Region to, Set<Long> sections) {
        LongArraySet set = new LongArraySet(sections.size());
        for (long s : sections) set.add(s);
        // The new region has the old one's clock; if the old one already ran in this phase, so has the new one (RegionTick.entities).
        ((RegionData) to.game).ranAt = ((RegionData) from.game).ranAt;
        move((RegionData) from.game, (RegionData) to.game, set::contains);
        if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.inherit(from.game, to.game);
    }

    @Override
    public void added(long section, Region to) {
        move(VOID, (RegionData) to.game, s -> s == section);
    }

    @Override
    public void removed(long section, Region from) {
        move((RegionData) from.game, VOID, s -> s == section);
    }

    @Override
    public void ended(Region r) {
        RegionData d = (RegionData) r.game;
        if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.retire(d);
        // fix: posted tick writes of the ended region go into its maps (moved to VOID below if any), later posts go on to the new owner.
        d.tickMail.close();
        RegionTicks.drainMail(d);
        // Entities that stood outside the land when it went (moved by others after their own tick) find their owner by position.
        for (Entity e : new ArrayList<>(d.ents.values())) {
            RegionData to = (RegionData) land.owner(sectionOf(e)).game;
            d.ents.remove(e);
            to.ents.add(e);
            ((FreeEntity) e).rustcore$zone(to);
        }
        int left = d.tickers.size() + d.pendingTickers.size() + d.events.size() + d.fresh.size() + d.pendingFresh.size()
            + RegionTicks.containers(d.blockTicks).size() + RegionTicks.containers(d.fluidTicks).size();
        if (left > 0) {
            check.problem(r + " ended with " + left + " things left; moved to VOID");
            move(d, VOID, null);
        }
    }

    /** Moves everything of the given sections (all if null) from one region to another, shifting scheduled ticks between their clocks. */
    private void move(RegionData from, RegionData to, LongPredicate sections) {
        if (from == to) return;
        if (from.ents.walking() || to.ents.walking()) throw new IllegalStateException("land change while a region walks its entities");
        // fix: tick writes posted to either region are applied before the ticks move (the Server thread holds both here).
        RegionTicks.drainMail(from);
        RegionTicks.drainMail(to);
        // Tickers of unloaded block entities are dropped here, as the original drops them on its next walk; VOID never walks its lists.
        from.tickers.removeIf(TickingBlockEntity::isRemoved);
        from.pendingTickers.removeIf(TickingBlockEntity::isRemoved);
        // GameJump: scheduled ticks move between clocks that followed the same game time jumps, so none skips or repeats a jump.
        clock.follow(from.region.clock());
        clock.follow(to.region.clock());
        long delta = to.region.clock().tickTime() - from.region.clock().tickTime();
        moveTicks(from.blockTicks, to.blockTicks, sections, delta);
        moveTicks(from.fluidTicks, to.fluidTicks, sections, delta);
        List<Entity> es = new ArrayList<>();
        for (Entity e : from.ents.values()) if (sections == null || sections.test(sectionOf(e))) es.add(e);
        for (Entity e : es) {
            from.ents.remove(e);
            to.ents.add(e);
            ((FreeEntity) e).rustcore$zone(to);
        }
        moveList(from.tickers, to.tickers, sections, FreeLevel::posOf);
        moveList(from.pendingTickers, to.pendingTickers, sections, FreeLevel::posOf);
        moveList(from.fresh, to.fresh, sections, BlockEntity::getBlockPos);
        moveList(from.pendingFresh, to.pendingFresh, sections, BlockEntity::getBlockPos);
        if (!from.events.isEmpty()) {
            ObjectLinkedOpenHashSet<BlockEventData> keep = new ObjectLinkedOpenHashSet<>();
            for (BlockEventData e : from.events) {
                if (sections == null || sections.test(sectionOfBlock(e.pos().getX(), e.pos().getZ()))) to.events.add(e);
                else keep.add(e);
            }
            from.events.clear();
            from.events.addAll(keep);
        }
        if (!from.toggles.isEmpty()) {
            // The torch toggle history goes with its positions, onto the new holder's clock.
            long fromNow = toggleNow(from);
            Toggles.move(from.toggles, to.toggles, sections == null ? null : t -> {
                BlockPos p = ((TorchToggleAccess) t).rustcore$pos();
                return sections.test(sectionOfBlock(p.getX(), p.getZ()));
            }, t -> ((TorchToggleAccess) t).rustcore$when(),
                (t, when) -> new net.minecraft.world.level.block.RedstoneTorchBlock.Toggle(((TorchToggleAccess) t).rustcore$pos(), when),
                fromNow, toggleNow(to) - fromNow);
        }
    }

    /**
     * The time a holder's torch toggles are stamped on. VOID never ticks, so its own clock stands still; its toggles are kept on the
     * shared clock instead, which moves on in every window (where land changes), so parked toggles age while their land is unloaded.
     */
    private long toggleNow(RegionData d) {
        return d == VOID ? clock.global() : d.region.clock().tickTime();
    }

    private static <T> void moveList(List<T> from, List<T> to, LongPredicate sections, java.util.function.Function<T, BlockPos> pos) {
        if (from.isEmpty()) return;
        if (sections == null) {
            to.addAll(from);
            from.clear();
            return;
        }
        Iterator<T> it = from.iterator();
        while (it.hasNext()) {
            T t = it.next();
            BlockPos p = pos.apply(t);
            if (sections.test(sectionOfBlock(p.getX(), p.getZ()))) {
                to.add(t);
                it.remove();
            }
        }
    }

    private static <T> void moveTicks(LevelTicks<T> from, LevelTicks<T> to, LongPredicate sections, long delta) {
        Long2ObjectMap<LevelChunkTicks<T>> cs = RegionTicks.containers(from);
        if (cs.isEmpty()) return;
        LongArrayList keys = new LongArrayList();
        for (long k : cs.keySet()) if (sections == null || sections.test(sectionOfChunk(ChunkPos.getX(k), ChunkPos.getZ(k)))) keys.add(k);
        for (int i = 0; i < keys.size(); i++) {
            ChunkPos pos = new ChunkPos(keys.getLong(i));
            LevelChunkTicks<T> c = cs.get(keys.getLong(i));
            from.removeContainer(pos);
            if (delta != 0) {
                // Only through the container's own methods (Lithium replaces its queue and sets the vanilla field to null). Out of
                // every LevelTicks here (no onTickAdded), so schedule only fills the container; addContainer below reads the new head.
                List<ScheduledTick<T>> old = c.getAll().toList();
                c.removeIf(t -> true);
                for (ScheduledTick<T> t : old) c.schedule(new ScheduledTick<>(t.type(), t.pos(), t.triggerTick() + delta, t.priority(), t.subTickOrder()));
            }
            to.addContainer(pos, c);
        }
    }

    // The window of this level (all regions held by the Server thread) and its chunk part.

    /** Who calls Entity.tick now: the number of the region tick on a pool thread, else the server tick of the phase. */
    public static int tickId() {
        RegionData d = RegionData.current();
        return d != null && Global.THREADS ? d.serial : tickNow;
    }

    public boolean synchronizedTicks() {
        return Global.THREADS && Lockstep.on();
    }

    private boolean running;

    public void beginLevel() {
        running = global.round.running(() -> Carpet.runsNormally(level));
    }

    public boolean runsNormally() {
        return synchronizedTicks() ? running : Carpet.runsNormally(level);
    }

    public void tickLevel() {
        global.tickLevel(this);
    }

    public void tickChunks(long elapsed) {
        // Lockstep only (RegionChunkMixin), which never takes the window STOP: the full window, every region at its tick end.
        if (!gate.holdsAll() || !global.globalOpen || global.stopWindow() || Thread.currentThread() != global.thread)
            throw new IllegalStateException("[free] Not all regions held before chunk tick");
        LevelChunks.tick(this, elapsed);
    }

    void advanceClock(RegionData d, boolean frozen) {
        if (frozen) clock.hold(d.region.clock());
        else clock.tick(d.region.clock(), d.u.nextDouble());
    }

    private final Queue<Entity> moved = new java.util.concurrent.ConcurrentLinkedQueue<>();
    boolean ticketsChanged;

    public static void movedSection(Entity entity) {
        RegionData owner = ((FreeEntity) entity).rustcore$zone();
        if (owner != null) owner.fl.moved.add(entity);
    }

    /** Includes entities moved by another entity after their own turn (e.g. a pearl). */
    void finishTransfers() {
        drain();
        if (ticketsChanged) {
            ticketsChanged = false;
            ((ChunkCacheAccess) level.getChunkSource()).rustcore$updateDistances();
        }
        Entity e;
        while ((e = moved.poll()) != null) {
            RegionData from = ((FreeEntity) e).rustcore$zone();
            if (from == null || from.fl != this) continue;
            RegionData to = zoneOf(e);
            if (to != from) transfer(e, from, to);
        }
    }

    /**
     * First in the window: the land changes since the last window, then new pinned areas.
     *
     * <p>In a window held by the STOP with regions stopped mid-tick: the summed spawn state only reads each region's last state
     * (a stopped region is not running); the posted tick writes go into the maps of the parked regions only (a stopped region drains its
     * own at its next blockTicks unit, or at its next parked window); the land changes only as far as LandQueue allows; changed pins are
     * not applied (they may merge or split any region) but make the next window a full park.
     */
    void windowBegin() {
        boolean full = !global.stopWindow();
        // Player ticket changes queued while regions ran (PlayerTicketMixin) run here, with every region held, in
        // order and before this window's own player moves; the window's end runs the spawn tracker's updates they queue (quietSpawnTracker).
        if (!Lockstep.on()) drainPlayerTickets(level);
        if (!synchronizedTicks() && SPAWN_STATE_TOTAL) spawnStateTotal();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.SPAWN_TOTAL);
        // fix: all regions are held: posted tick writes go into their maps before land changes move them (RegionTicks mailbox).
        if (full) RegionTicks.drainAll(this);
        else RegionTicks.drainParked(this, global::parked);
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.MAIL);
        drain();
        if (full) pins();
        else if (pinsChanged()) global.fullParkNext("pins");
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.LAND);
    }

    /**
     * In a window held by the STOP, whether the pinned boxes changed (looked at no more often than {@link #pins} looks); nothing is
     * applied, and the next look is not put off, so the full park that follows applies them.
     */
    private boolean pinsChanged() {
        if (rustcore.Pinned.OFF) return false;
        int now = server.getTickCount();
        if (pinsLooked && now - pinsAt >= 0 && now - pinsAt < 20) return false;
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        List<int[]> boxes = rustcore.Pinned.sectionBoxes(level, ((rustcore.mixin.free.DistanceAccess) dm).rustcore$tickets());
        boolean changed = !java.util.Arrays.equals(Pins.signature(boxes), pinSignature);
        if (!changed) {
            pinsLooked = true;
            pinsAt = now;
        }
        return changed;
    }

    /**
     * Pinning, once per second, where land may change (no region ticks): the boxes of config/ruby/pinned-areas
     * and the forced chunks of this level. When they changed, the land follows (merges and splits); with none, nothing changes.
     */
    private void pins() {
        if (rustcore.Pinned.OFF) return;
        int now = server.getTickCount();
        if (pinsLooked && now - pinsAt >= 0 && now - pinsAt < 20) return;
        pinsLooked = true;
        pinsAt = now;
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        List<int[]> boxes = rustcore.Pinned.sectionBoxes(level, ((rustcore.mixin.free.DistanceAccess) dm).rustcore$tickets());
        long[] sig = Pins.signature(boxes);
        boolean same = java.util.Arrays.equals(sig, pinSignature);
        if (!same) pinsNow = Pins.of(boxes);
        cellPins = rustcore.region.FreeCells.ON && rustcore.Pinned.cellsOff() && !pinsNow.isEmpty() ? pinsNow : null;
        if (same) return;
        pinSignature = sig;
        Pins p = pinsNow;
        long merges = land.merges, splits = land.splits;
        spins = 0;
        land.setPins(p);
        publishOwners();
        landOps++;
        LOG.info("[free] {}: pinned {} sections in {} groups ({} boxes); land: {} merges, {} splits, {} regions", level.dimension().location(),
            p.size(), p.groups(), boxes.size(), land.merges - merges, land.splits - splits, land.regions().size());
    }

    /**
     * Last in the window: entity management, then what the region ticks read until the next window (clock, tracker entries per region,
     * the mob cap counts, which chunks may tick, the chunk lists), the tracker of VOID and the audit.
     */
    void windowEnd() {
        ProfilerFiller p = level.getProfiler();
        p.push("rustcore-window");
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.END_PREP);
        if (!synchronizedTicks()) ((rustcore.mixin.free.FreeServerLevelAccess) level).rustcore$entityManager().tick();
        else finishTransfers();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.ENTITY_MANAGER);
        // As ServerCore's tickChunks ends with clear(); nothing reads the set in free mode (no tickChunks), so only the clear is left.
        if (broadcastSet != null) broadcastSet.clear();
        drain();
        if (Global.THREADS) publishTickingRange();
        stamp = server.getTickCount();
        tickNow = stamp;
        transfersThisPhase = 0;
        clock.sync(level.getGameTime(), stamp);
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.END_PREP);
        if (!synchronizedTicks()) prepareRegionChunks();
        p.pop();
        // The audit compares every region's lists with the land and the clocks; with regions stopped mid-tick it would count their
        // half-walked lists, so it runs only in full windows (its turn is skipped otherwise).
        if (!global.stopWindow()) check.afterPhase(windowEntities);
        else check.reportOnly();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.END_PREP);
    }

    /**
     * What region ticks read until the next window. In a window held by the STOP: the tracker entries are bucketed for every
     * region (a region thread walks a copy of its list and skips entries of other zones, RegionTracker.tick) and the chunk lists are published whole (a region reads the map once, at the start of its chunk unit); the mob cap
     * count is made for every region (countEntities: nobody reads it at a safe point); which chunks may tick (with their snapshot) and the
     * near-chunk count are made only for parked regions. A stopped region keeps those from its last upkeep, all of one window, until it is
     * parked (owed park after -Druby.free.owedParkMs at the latest).
     */
    private void prepareRegionChunks() {
        // Lockstep already counted the level for spawning and never runs per-region cells.
        RegionTracker.bucket(this);
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.BUCKET);
        countEntities();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.COUNT_ENTITIES);
        if (chunksChanged) {
            chunksChanged = false;
            Long2ObjectOpenHashMap<long[]> view = new Long2ObjectOpenHashMap<>(chunks.size());
            for (Long2ObjectMap.Entry<LongArrayList> e : chunks.long2ObjectEntrySet()) view.put(e.getLongKey(), e.getValue().toLongArray());
            chunksView = view;
        }
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.END_PREP);
        eligible();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.ELIGIBLE);
        // Carpet's /spawn tracking cycle of this level (needs the chunk counts of eligible()).
        if (Carpet.SPAWN_TRACKING) Carpet.spawnWindow(this, runsNormally());
        RegionTracker.tick(this, VOID);
        RegionTracker.showMoved(this);
        // Last before the regions run again, whatever eligible() asked (a STOP window asks only for parked regions).
        quietSpawnTracker();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.TRACKER);
    }

    /**
     * Server thread, every region held. Region threads reach the level's
     * spawn-distance tracker (naturalSpawnChunkCounter) through the mob cap: NaturalSpawner.spawnForChunk -> SpawnState.canSpawnForCategory
     * -> LocalMobCapCalculator.getPlayersNear -> ChunkMap.getPlayersCloseForSpawning -> DistanceManager.hasPlayersNearby, which first runs
     * the tracker's queued updates. That is safe only while nothing is queued (runUpdates then returns at once and the call only reads), and
     * so every window must leave the queue empty before regions run again: player moves in the window (addPlayer/removePlayer) queue
     * updates. Previously, eligible() did that by accident: it asks hasPlayersNearby for every ticking chunk of every region. A STOP
     * window asks it only for parked regions, so a level whose ticking chunks all belong to stopped regions kept its queue, and the
     * upgrade to a full park (Global.fullParkNow) let stopped regions run in the middle of tickServer. Here the updates run explicitly:
     * hasPlayersNearby of any position runs them all (vanilla runAllUpdates; the position only picks what it returns). One call per level
     * and window; when nothing is queued it costs one queue test.
     */
    void quietSpawnTracker() {
        if (synchronizedTicks()) return; // lockstep: the chunk ticks run on the Server thread (LevelChunks), unchanged
        quietSpawnTracker(level);
    }

    /**
     * {@link #quietSpawnTracker()} for any level, also one without a FreeLevel; Global.tickFree runs it for every
     * level as the last step before the window's release. Not in lockstep (its chunk ticks run on the Server thread, unchanged).
     */
    static void quietSpawnTracker(ServerLevel level) {
        if (Global.THREADS && Lockstep.on()) return;
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        if (dm != null) ((rustcore.mixin.free.DistanceAccess) dm).rustcore$hasPlayersNearby(0L);
    }

    /**
     * Runs the player ticket changes PlayerTicketMixin queued for this level's DistanceManager, in order (a no-op
     * unless the current thread may change the trackers now, Global.playerTrackersFree). Static, so the window also
     * empties the queue of a level without a FreeLevel (the mixin queues for every DistanceManager).
     */
    static void drainPlayerTickets(ServerLevel level) {
        if (((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager() instanceof PlayerTicketQueue q) q.rustcore$drainPlayers();
    }

    /**
     * Eligible chunk pre-filter (-Druby.free.prefilter=off for the old path, =check to compute both and count differences): a chunk without players nearby
     * (DistanceManager.hasPlayersNearby false) skips isNaturalSpawningAllowed and anyPlayerCloseEnoughForSpawning, which then gives false
     * at once; only while rustcore.free.SpawnAudit finds all three the original methods.
     */
    static final String PREFILTER = FreeSwitches.mode("ruby.free.prefilter", true);
    /** Eligible set reuse (-Druby.free.eligibleReuse=off for the old path): the eligible sets of a region are two kept sets, swapped as ChunkSnap. */
    static final boolean ELIGIBLE_REUSE = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.eligibleReuse", false));
    /** Decided once, when the first window runs (all level classes are in by then). */
    private static volatile Boolean prefilterOk;
    /** The pre-filter decision with its reason, for the Global report line ("not decided" until the first window). */
    private static volatile String prefilterState = "not decided";
    /** Once a level of another class than ServerLevel was refused (a subclass may override isNaturalSpawningAllowed; the call is virtual). */
    private static volatile boolean subclassLogged;
    /** Check mode: positions where the pre-filter and the old path disagreed (should stay 0). */
    static final java.util.concurrent.atomic.AtomicLong prefilterMisses = new java.util.concurrent.atomic.AtomicLong();

    private static boolean prefilter() {
        Boolean ok = prefilterOk;
        if (ok == null) {
            synchronized (FreeLevel.class) {
                ok = prefilterOk;
                if (ok == null) {
                    FreeSwitches.logOnce();
                    if (FreeSwitches.OFF.equals(PREFILTER)) {
                        ok = false;
                        prefilterState = "off: switched off";
                    } else {
                        String why = SpawnAudit.refusal();
                        ok = why == null;
                        prefilterState = ok ? (FreeSwitches.CHECK.equals(PREFILTER) ? "on, check mode" : "on") : "off: " + why;
                        if (ok) LOG.info("[free] eligible pre-filter on (hasPlayersNearby first; the spawn checks are the originals){}", FreeSwitches.CHECK.equals(PREFILTER) ? ", check mode" : "");
                        else LOG.warn("[free] eligible pre-filter off: {}", why);
                    }
                    prefilterOk = ok;
                }
            }
        }
        return ok;
    }

    /** For the Global report line: "pre-filter on", "pre-filter on, check (differences N)", or "pre-filter off: reason". */
    static String prefilterReport() {
        Boolean ok = prefilterOk;
        if (Boolean.TRUE.equals(ok) && FreeSwitches.CHECK.equals(PREFILTER)) return "pre-filter on, check (differences " + prefilterMisses.get() + ")";
        return "pre-filter " + prefilterState;
    }

    /** Which own chunks may tick (as ServerChunkCache.tickChunks decides), computed here because hasPlayersNearby runs updates. */
    private void eligible() {
        long t0 = System.nanoTime();
        rustcore.mixin.free.ChunkMapAccess map = (rustcore.mixin.free.ChunkMapAccess) level.getChunkSource().chunkMap;
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        rustcore.mixin.free.DistanceAccess dmA = (rustcore.mixin.free.DistanceAccess) dm;
        rustcore.Platform platform = rustcore.Platform.get();
        boolean pre = prefilter();
        if (pre && level.getClass() != ServerLevel.class) {
            // The audit saw only ServerLevel.isNaturalSpawningAllowed; a subclass's own override was not audited, so the old path.
            pre = false;
            if (!subclassLogged) {
                subclassLogged = true;
                LOG.warn("[free] eligible pre-filter off for levels of {} (only ServerLevel itself is audited)", level.getClass().getName());
            }
        }
        boolean check = pre && FreeSwitches.CHECK.equals(PREFILTER);
        boolean partial = global.stopWindow();
        for (Region r : land.regions()) {
            // A region stopped mid-tick keeps the eligible set and snapshot of its last upkeep (it may be walking them: RegionTick.chunks).
            if (partial && !global.parked(r)) continue;
            RegionData d = (RegionData) r.game;
            // The spare set, cleared. It was published two windows ago; region ticks read only the set published by the last window.
            it.unimi.dsi.fastutil.longs.LongOpenHashSet set;
            if (ELIGIBLE_REUSE && d.eligibleSpare != null) {
                set = d.eligibleSpare;
                set.clear();
            } else {
                set = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            }
            // Every position in walk order with its holder and bit, for RegionTick.chunks (ChunkSnap); the spare copy, not the published one.
            ChunkSnap snap = d.snapSpare != null ? d.snapSpare : new ChunkSnap();
            snap.begin(map.rustcore$visibleMap());
            for (long s : r.sections()) {
                LongArrayList l = chunks.get(s);
                if (l == null) continue;
                long[] a = l.elements();
                for (int i = 0, size = l.size(); i < size; i++) {
                    long pos = a[i];
                    net.minecraft.server.level.ChunkHolder h = map.rustcore$visible(pos);
                    boolean e = false;
                    LevelChunk c = h == null ? null : h.getTickingChunk();
                    if (c != null) {
                        // The chunk's own ChunkPos, as ServerChunkCache.tickChunks passes it (no new one per chunk); the same position.
                        ChunkPos cp = c.getPos();
                        if (pre && !dmA.rustcore$hasPlayersNearby(pos)) {
                            // anyPlayerCloseEnoughForSpawning returns false at its first test, so n is false: only the forced ticks remain.
                            e = platform.shouldForceTicks(dm, pos);
                            if (check) {
                                boolean old = level.isNaturalSpawningAllowed(cp) && map.rustcore$playerCloseForSpawning(cp) || platform.shouldForceTicks(dm, pos);
                                if (old != e && prefilterMisses.incrementAndGet() <= 10) LOG.warn("[free] eligible pre-filter differs at {}: old {}, new {}", cp, old, e);
                            }
                        } else {
                            boolean n = level.isNaturalSpawningAllowed(cp) && map.rustcore$playerCloseForSpawning(cp);
                            e = n || platform.shouldForceTicks(dm, pos);
                        }
                        if (e) set.add(pos);
                    }
                    snap.add(pos, h, e);
                }
            }
            snap.end(map.rustcore$visibleMap());
            // Give back a table kept from a larger past (clear() costs its whole capacity); rehashes only when the table is above twice
            // what the content needs, so a steady region keeps its table. Region ticks only ask contains(), so the table size is not visible.
            if (ELIGIBLE_REUSE) set.trim(Math.max(16, set.size() * 2));
            d.eligibleSpare = ELIGIBLE_REUSE ? d.eligible : null;
            d.eligible = set;
            d.snapSpare = d.chunkSnap;
            d.chunkSnap = snap;
        }
        long t1 = System.nanoTime();
        spawnChunks();
        global.eligibleNanos += t1 - t0;
        global.spawnChunksNanos += System.nanoTime() - t1;
    }

    /**
     * The chunk count of the mob cap, as DistanceManager.getNaturalSpawnChunkCount gives it to ServerChunkCache.tickChunks: every chunk
     * within 8 (a 17 x 17 square) of a chunk with a player, ticking or not, counted once; each region gets those on its land, so the caps
     * of all regions add up to the original cap. Server thread, regions parked (or not running).
     */
    /** spawnChunks(): the chunks counted so far and the owners of the sections around one player chunk, kept between calls. */
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet spawnCounted = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private final RegionData[] spawnZones = new RegionData[25];

    private void spawnChunks() {
        // In a window held by the STOP only parked regions get the new count (counted into a scratch field, then published); a
        // region stopped mid-tick keeps the count of its last upkeep with the eligible set of the same window.
        boolean partial = global.stopWindow();
        for (Region r : land.regions()) ((RegionData) r.game).nearNext = 0;
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        it.unimi.dsi.fastutil.longs.LongOpenHashSet counted = spawnCounted;
        counted.clear();
        RegionData[] near = spawnZones;
        for (Long2ObjectMap.Entry<it.unimi.dsi.fastutil.objects.ObjectSet<net.minecraft.server.level.ServerPlayer>> e
                : ((rustcore.mixin.free.DistanceAccess) dm).rustcore$playersPerChunk().long2ObjectEntrySet()) {
            if (e.getValue() == null || e.getValue().isEmpty()) continue;
            int x = ChunkPos.getX(e.getLongKey()), z = ChunkPos.getZ(e.getLongKey());
            // Counter chunks on no region's land (not loaded: small view distance, still loading) count for the players' region.
            RegionData home = zoneOfChunk(x, z);
            // The square covers at most 5 x 5 sections; each owner is looked up once (owners does not change during this walk).
            java.util.Arrays.fill(near, null);
            int sx = (x - 8) >> 2, sz = (z - 8) >> 2;
            for (int dx = -8; dx <= 8; dx++) {
                int cx = x + dx, row = ((cx >> 2) - sx) * 5;
                for (int dz = -8; dz <= 8; dz++) {
                    int cz = z + dz;
                    if (!counted.add(ChunkPos.asLong(cx, cz))) continue;
                    int k = row + (cz >> 2) - sz;
                    RegionData d = near[k];
                    if (d == null) near[k] = d = zoneOfChunk(cx, cz);
                    if (d == VOID) d = home;
                    if (d != VOID) d.nearNext++;
                }
            }
        }
        for (Region r : land.regions()) {
            if (partial && !global.parked(r)) continue;
            RegionData d = (RegionData) r.game;
            d.nearChunks = d.nearNext;
        }
    }

    // Our false pass replaces a gameplay tick, not a maintenance tick. Frozen gameplay must not expire tickets.
    private static final ThreadLocal<FreeLevel> FROZEN_CACHE = new ThreadLocal<>();

    public void deferredCacheTick(java.util.function.BooleanSupplier haveTime) {
        if (level.tickRateManager().runsNormally()) {
            level.getChunkSource().tick(haveTime, false);
            return;
        }
        FreeLevel previous = FROZEN_CACHE.get();
        FROZEN_CACHE.set(this);
        try {
            level.getChunkSource().tick(haveTime, false);
        } finally {
            if (previous == null) FROZEN_CACHE.remove();
            else FROZEN_CACHE.set(previous);
        }
    }

    public boolean skipDeferredPurge() {
        if (FROZEN_CACHE.get() != this) return false;
        FROZEN_CACHE.remove();
        return true;
    }

    /** After the window, without the regions: the chunk system (tickChunks is skipped by false). Entity management ran in the window. */
    void chunkPartFree(java.util.function.BooleanSupplier haveTime) {
        ProfilerFiller p = level.getProfiler();
        p.push("chunkSource");
        deferredCacheTick(haveTime);
        p.pop();
    }

    // The phase: all regions of this level, one after another (mode turn).

    /**
     * Runs where the original level tick walks its entity list (or, when the level is empty for a while and skips its entities, just
     * before entity management). Each region tick does what the original level tick did for its land.
     */
    public void phase(Consumer<Entity> entityTick, boolean entities) {
        if (phaseRan) return;
        phaseRan = true;
        runPhase(entityTick, entities, true, null);
    }

    /** In the window: the level tick hands over its entity consumer instead of walking its entities. */
    public void windowEntities(Consumer<Entity> entityTick) {
        windowTick = entityTick;
        windowEntities = true;
    }

    /** After the window, the region ticks of this level, in turn on the Server thread, through the gate. */
    void windowPhase(Global g) {
        // A level that did not tick in this window (added meanwhile) waits for its first window.
        if (windowStamp != server.getTickCount()) return;
        runPhase(windowEntities ? windowTick : null, windowEntities, false, g);
    }

    /** After the region ticks, without STOP: the chunk system (tickChunks is skipped by false) and entity management. */
    void chunkPart(java.util.function.BooleanSupplier haveTime) {
        ProfilerFiller p = level.getProfiler();
        p.push("chunkSource");
        deferredCacheTick(haveTime);
        p.popPush("entityManagement");
        ((rustcore.mixin.free.FreeServerLevelAccess) level).rustcore$entityManager().tick();
        p.pop();
    }

    private void runPhase(Consumer<Entity> entityTick, boolean entities, boolean spawners, Global g) {
        long begin = System.nanoTime();
        ProfilerFiller p = level.getProfiler();
        p.push("rustcore-regions");
        stamp = server.getTickCount();
        tickNow = stamp;
        transfersThisPhase = 0;
        clock.sync(level.getGameTime(), stamp);
        drain();
        pins();
        // Carpet's frozen tickChunks runs no custom spawners.
        if (spawners && level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING) && Carpet.runsNormally(level)) {
            ChunkCacheAccess ca = (ChunkCacheAccess) level.getChunkSource();
            level.tickCustomSpawners(ca.rustcore$spawnEnemies(), ca.rustcore$spawnFriendlies());
        }
        RegionTracker.bucket(this);
        countEntities();
        spawnChunks();
        if (Carpet.SPAWN_TRACKING) Carpet.spawnWindow(this, runsNormally());
        for (Region r : land.regions()) tickRegion((RegionData) r.game, entityTick, entities, g);
        // A region split off during this phase from one that had not ticked yet is behind; it ticks now. Fresh land starts now.
        boolean more = true;
        while (more) {
            more = false;
            for (Region r : land.regions()) {
                RegionData d = (RegionData) r.game;
                if (d.phase != stamp) clock.follow(r.clock()); // GameJump: a jump back must not leave it ahead of the shared time
                if (d.phase != stamp && r.clock().tickTime() < clock.global()) {
                    // A parked region does not tick; do not try it again in this phase.
                    if (tickRegion(d, entityTick, entities, g)) more = true;
                    else d.phase = stamp;
                }
            }
        }
        if (SPAWN_STATE_TOTAL) spawnStateTotal();
        // Land changes held back by drainInPhase (a merge of regions on different ticks), now that the phase has run.
        drain();
        RegionTracker.tick(this, VOID);
        p.pop();
        phases++;
        phaseNanos += System.nanoTime() - begin;
        check.afterPhase(entities);
    }

    /** Summed spawn state (-Druby.free.spawnStateTotal=off: each region writes its own state, the last one stays): see {@link #spawnStateTotal}. */
    static final boolean SPAWN_STATE_TOTAL = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.spawnStateTotal", false));

    /**
     * ServerChunkCache.lastSpawnState (read by /spawn mobcaps, the debug screen and mods) is the level's mob cap state of the last
     * tickChunks. Each region made its own and wrote it there, from several threads, so readers saw one region. Here, with no region
     * ticking: one region gives its state as it is (as the original's); several give a state with the chunk count and the mob counts
     * of all of them summed (no spawn potential or per-player caps: only spawning reads those, and regions spawn with their own states).
     */
    private void spawnStateTotal() {
        net.minecraft.world.level.NaturalSpawner.SpawnState one = null;
        int states = 0, chunks = 0;
        for (Region r : land.regions()) {
            net.minecraft.world.level.NaturalSpawner.SpawnState s = ((RegionData) r.game).spawnState;
            if (s == null) continue;
            states++;
            one = s;
            chunks += s.getSpawnableChunkCount();
        }
        if (states == 0) return;
        ChunkCacheAccess ca = (ChunkCacheAccess) level.getChunkSource();
        if (states == 1) {
            ca.rustcore$lastSpawnState(one);
            return;
        }
        net.minecraft.world.level.NaturalSpawner.SpawnState total = net.minecraft.world.level.NaturalSpawner.createState(chunks, java.util.List.of(), (pos, consumer) -> {},
            new net.minecraft.world.level.LocalMobCapCalculator(level.getChunkSource().chunkMap));
        it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<net.minecraft.world.entity.MobCategory> counts = ((rustcore.mixin.free.SpawnStateAccess) (Object) total).rustcore$counts();
        for (Region r : land.regions()) {
            net.minecraft.world.level.NaturalSpawner.SpawnState s = ((RegionData) r.game).spawnState;
            if (s == null) continue;
            for (it.unimi.dsi.fastutil.objects.Object2IntMap.Entry<net.minecraft.world.entity.MobCategory> e : s.getMobCategoryCounts().object2IntEntrySet()) counts.addTo(e.getKey(), e.getIntValue());
        }
        ca.rustcore$lastSpawnState(total);
    }

    /** Like the original, the mob cap counts every loaded entity, not only those in tick lists; each region counts those on its land. */
    private void countEntities() {
        // NoTickCompat: with C2ME notickvd the original mob cap leaves out entities in no-tick-only chunks; d.counted stays complete
        // (entity searches of the cells use it), the mob cap reads d.capCounted.
        it.unimi.dsi.fastutil.longs.LongSet noTick = NoTickCompat.noTickOnly(level);
        // In a window held by the STOP the regions stopped mid-tick are counted as well. Their only reader,
        // NaturalSpawner.createState at the start of the chunk unit, reads the list once and has no safe point inside (the first yieldPoint
        // comes after it; the FreeCells reader runs only with cells, which force a full park), so a stopped region is never reading it, and
        // its next chunk unit gets this window's count instead of one from its last upkeep (which could let it spawn past the cap).
        for (RegionData d : all()) {
            d.counted.clear();
            d.countedAt = stamp;
            if (noTick == null) d.capCounted = null;
            else if (d.capCounted == null) d.capCounted = new java.util.ArrayList<>();
            else d.capCounted.clear();
        }
        // Cleared before the count, on the server thread with no region tick running: what becomes visible after it is in the queue.
        visibleSince.clear();
        if (noTick == null) {
            for (Entity e : level.getAllEntities()) zoneOf(e).counted.add(e);
        } else {
            for (Entity e : level.getAllEntities()) {
                RegionData z = zoneOf(e);
                z.counted.add(e);
                if (!noTick.contains(e.chunkPosition().toLong())) z.capCounted.add(e);
            }
        }
    }

    private boolean tickRegion(RegionData d, Consumer<Entity> entityTick, boolean entities, Global g) {
        if (d.region.retired() || d.phase == stamp) return false;
        clock.follow(d.region.clock()); // GameJump: a jump back must not leave it ahead of the shared time
        if (d.region.clock().tickTime() >= clock.global()) return false;
        if (g != null && !g.beginTurn(d.region)) return false;
        d.phase = stamp;
        d.ranAt = stamp;
        ticking = d;
        RegionData.serverOwn = d;
        try {
            RegionTick.run(this, d, entityTick, entities, g);
        } finally {
            RegionData.serverOwn = null;
            ticking = null;
            if (g != null) g.endTurn();
        }
        regionTicks++;
        drainInPhase();
        return true;
    }
}
