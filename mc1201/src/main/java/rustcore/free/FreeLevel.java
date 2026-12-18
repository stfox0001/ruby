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

/** Manages regions, clocks, routing fields, and section ownership for one ServerLevel.
 * Land changes during a region tick wait for the window; all land mutations run on the Server thread. */
public final class FreeLevel implements Land.Moves {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int ADD = LandQueue.ADD, REMOVE = LandQueue.REMOVE;

    /** Current phase server tick; entities record this when ticked. */
    public static volatile int tickNow;
    final java.util.concurrent.atomic.LongAdder doubles = new java.util.concurrent.atomic.LongAdder();
    volatile String lastDouble = "";
    /** Double ticks separated by a mount or dismount; matches vanilla behavior, so counted but not audited. */
    final java.util.concurrent.atomic.LongAdder remounts = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.AtomicBoolean DOUBLE_STACK = new java.util.concurrent.atomic.AtomicBoolean();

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
        if (DOUBLE_STACK.compareAndSet(false, true)) LOG.error("[free] AUDIT entity ticked twice in one tick, the second time here (logged once): {}", what, new Throwable("second tick"));
        if (RuntimeDetect.ON) RuntimeDetect.onDoubleTick(e, fl);
    }

    public final ServerLevel level;
    final MinecraftServer server;
    final LongPredicate tickCheck;
    final Gate gate;
    final Global global;
    final Land land;
    final Clock clock;
    public final RegionTicks<Block> blockTicks;
    public final RegionTicks<Fluid> fluidTicks;
    public final RegionTickList tickList;
    final RegionData VOID;
    public final RegionRandom random;
    public final RegionNeighbors neighbors;
    /** Section owners and their generation are published together; a published map is never mutated. */
    private record Owners(Long2ObjectOpenHashMap<RegionData> map, long generation) {}
    private volatile Owners owners = new Owners(new Long2ObjectOpenHashMap<>(), 0L);
    private static final boolean PLAYER_ZONE_CACHE = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.playerZoneCache"), "on").trim());
    private static final boolean PLAYER_ZONE_STATS = PLAYER_ZONE_CACHE
        && "on".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.playerZoneStats"), "off").trim());
    private final java.util.concurrent.atomic.LongAdder playerZoneHits = PLAYER_ZONE_STATS ? new java.util.concurrent.atomic.LongAdder() : null;
    private final java.util.concurrent.atomic.LongAdder playerZoneMisses = PLAYER_ZONE_STATS ? new java.util.concurrent.atomic.LongAdder() : null;
    /** Section to loaded chunk positions; Server thread only. */
    final Long2ObjectOpenHashMap<LongArrayList> chunks = new Long2ObjectOpenHashMap<>();
    /** Immutable snapshot of chunks for region threads, published in the window. */
    volatile Long2ObjectOpenHashMap<long[]> chunksView = new Long2ObjectOpenHashMap<>();
    private boolean chunksChanged;
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet changedChunkSections = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    final WindowDelta.Owners windowOwners = new WindowDelta.Owners();
    /** Double-buffered ticking range snapshot published to DistanceManager in each window. */
    private it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap tickingSnapActive;
    private it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap tickingSnapSpare;
    private long tickingSnapVersion = -1;
    private boolean tickingSnapKeysChanged = true;
    final java.util.concurrent.ConcurrentLinkedQueue<net.minecraft.server.level.ServerPlayer> movedPlayers = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Entities that became visible or stopped ticking since the window count, so cells do not miss them. */
    final java.util.concurrent.ConcurrentLinkedQueue<Entity> visibleSince = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Land changes queued for the window in order. */
    private final LandQueue pending = new LandQueue();
    RegionData ticking;
    int stamp;
    public boolean phaseRan;
    /** Total entities across all region tick lists (updated from region threads). */
    final java.util.concurrent.atomic.AtomicInteger listed = new java.util.concurrent.atomic.AtomicInteger();
    private int spins;
    volatile Consumer<Entity> windowTick;
    public volatile boolean windowEntities;
    public int windowStamp = Integer.MIN_VALUE;
    final FreeCheck check;

    private int pinsAt;
    private boolean pinsLooked;
    private long[] pinSignature = new long[0];
    private Pins pinsNow = Pins.NONE;
    volatile Pins cellPins;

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
        land.single = Lockstep.oneRegion();
        blockTicks = new RegionTicks<>(this, true, tickCheck, level.getProfilerSupplier());
        fluidTicks = new RegionTicks<>(this, false, tickCheck, level.getProfilerSupplier());
        tickList = new RegionTickList(this);
        random = level.random instanceof RegionRandom r && r.level == level ? r : new RegionRandom(level.random, level);
        neighbors = originalNeighbors instanceof RegionNeighbors n && n.level == level ? n : new RegionNeighbors(originalNeighbors, level);
        check = new FreeCheck(this);
        LOG.info("[free] {}: regions in mode {}", level.dimension().location(), Free.MODE);
    }

    /** Installs passthrough random and neighbor routers before Forge load listeners cache those fields. */
    public static void passthrough(ServerLevel level) {
        rustcore.mixin.free.FreeLevelAccess a = (rustcore.mixin.free.FreeLevelAccess) level;
        if (!(level.random instanceof RegionRandom)) a.rustcore$setRandom(new RegionRandom(level.random, level));
        NeighborUpdater n = a.rustcore$neighbors();
        if (!(n instanceof RegionNeighbors)) a.rustcore$setNeighbors(new RegionNeighbors(n, level));
    }

    public static void noPassthrough(ServerLevel level) {
        if (of(level) != null) return;
        rustcore.mixin.free.FreeLevelAccess a = (rustcore.mixin.free.FreeLevelAccess) level;
        if (level.random instanceof RegionRandom r && r.level == level) a.rustcore$setRandom(r.before);
        if (a.rustcore$neighbors() instanceof RegionNeighbors n && n.level == level) a.rustcore$setNeighbors(n.before);
    }

    public void installSafeMaps() {
        SafeMaps.install(level);
        broadcastSet = SafeMaps.broadcastSet(level);
        publishTickingRange();
    }

    /** Publishes a lock-free ticking-range snapshot to DistanceManager.
     * Server thread only while regions are parked, so the spare buffer is never read concurrently. */
    void publishTickingRange() {
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        if (!(dm instanceof TickingRangeSnap target)) return;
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

    private java.util.Set<?> broadcastSet;
    java.util.HashMap<Object, Object> carpetLocal;
    java.util.HashSet<Object> carpetFirst;
    long carpetTime;

    public static FreeLevel of(Object level) {
        return level instanceof FreeHolder h ? h.rustcore$free() : null;
    }

    public static void becameVisible(Object entity) {
        if (!(entity instanceof Entity e) || e.isRemoved()) return;
        FreeLevel fl = of(e.level());
        if (fl != null && !fl.synchronizedTicks()) fl.visibleSince.add(e);
    }


    public static long sectionOfChunk(int cx, int cz) {
        return Land.key(cx >> 2, cz >> 2);
    }

    public static long sectionOfBlock(int x, int z) {
        return Land.key(x >> 6, z >> 6);
    }

    public RegionData zoneAt(int x, int z) {
        return zoneOfSection(sectionOfBlock(x, z));
    }

    public RegionData zoneAt(BlockPos pos) {
        return zoneAt(pos.getX(), pos.getZ());
    }

    public RegionData zoneOfChunk(int cx, int cz) {
        return zoneOfSection(sectionOfChunk(cx, cz));
    }

    public RegionData zoneOfSection(long s) {
        return zoneOfSection(owners, s);
    }

    private RegionData zoneOfSection(Owners snapshot, long s) {
        RegionData d = snapshot.map().get(s);
        return d != null ? d : VOID;
    }

    /** Cached lookup keyed by level, section, and owners generation; volatile read is the linearization point. */
    RegionData zoneAt(Entity entity, int x, int z) {
        if (!PLAYER_ZONE_CACHE || !(entity instanceof PlayerZoneAccess access) || entity.level() != level) return zoneAt(x, z);
        long section = sectionOfBlock(x, z);
        Owners snapshot = owners;
        PlayerZoneAccess.Entry last = access.rustcore$playerZone();
        if (last != null && last.section() == section && last.generation() == snapshot.generation() && last.zone().fl == this) {
            if (PLAYER_ZONE_STATS) playerZoneHits.increment();
            return last.zone();
        }
        RegionData d = zoneOfSection(snapshot, section);
        access.rustcore$playerZone(new PlayerZoneAccess.Entry(section, snapshot.generation(), d));
        if (PLAYER_ZONE_STATS) playerZoneMisses.increment();
        return d;
    }

    RegionData zoneOf(Entity e) {
        return zoneAt(e, e.getBlockX(), e.getBlockZ());
    }

    String playerZoneStats() {
        return PLAYER_ZONE_STATS ? ", player zone hits " + playerZoneHits.sumThenReset()
            + " misses " + playerZoneMisses.sumThenReset() : "";
    }

    static long sectionOf(Entity e) {
        return sectionOfBlock(e.getBlockX(), e.getBlockZ());
    }

    public long tickTimeOf(long section) {
        return zoneOfSection(section).region.clock().tickTime();
    }

    List<RegionData> all() {
        List<Region> rs = land.regions();
        List<RegionData> out = new ArrayList<>(rs.size() + 1);
        out.add(VOID);
        for (Region r : rs) out.add((RegionData) r.game);
        return out;
    }

    Long2ObjectOpenHashMap<RegionData> owners() {
        return owners.map();
    }

    /** Sleeping block-entity wrappers (Canary/Radium/Lithium) return null from getPos(); fall back to TickerPos. */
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


    public void chunkLoaded(LevelChunk c) {
        ChunkPos p = c.getPos();
        long s = sectionOfChunk(p.x, p.z), pos = p.toLong();
        chunkLoads++;
        LongArrayList l = chunks.get(s);
        if (l == null) chunks.put(s, l = new LongArrayList(4));
        if (l.contains(pos)) return;
        l.add(pos);
        chunksChanged = true;
        if (WindowDelta.ON) changedChunkSections.add(s);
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
        if (WindowDelta.ON) changedChunkSections.add(s);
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
        // Apply land changes only in an open window with all involved regions parked and no older op queued,
        // so mid-tick regions never change land and newer ops cannot overtake queued ones.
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

    private void drain() {
        if (Global.THREADS && global.stopWindow()) pending.drain(land, global::parked, this::apply);
        else pending.drain(this::apply);
    }

    /** Finishes draining tick mail and queued land ops after upgrading to a full park on the Server thread. */
    void afterUpgrade() {
        RegionTicks.drainAll(this);
        drain();
    }

    java.util.Set<Region> landBlockers() {
        return pending.isEmpty() ? java.util.Set.of() : pending.blockers(land, global::parked);
    }

    int landPending() {
        return pending.size();
    }

    /** Drains queued land ops up to the first merge of regions on different tick clocks, which waits for phase end. */
    private void drainInPhase() {
        long[] o;
        while ((o = pending.peek()) != null && !mergesApart((int) o[0], o[1])) {
            pending.poll();
            apply((int) o[0], o[1]);
        }
    }

    private boolean mergesApart(int kind, long s) {
        if (kind != ADD || land.hasLand(s)) return false;
        Region first = null;
        for (Region r : land.joining(s)) {
            clock.follow(r.clock());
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
        Owners previous = owners;
        Long2ObjectOpenHashMap<RegionData> m = new Long2ObjectOpenHashMap<>(previous.map().size() + 4);
        for (Region r : land.regions()) for (long sec : r.sections()) m.put(sec, (RegionData) r.game);
        owners = new Owners(m, previous.generation() + 1L);
        landOps++;
    }

    @Override
    public void created(Region r) {
        r.game = new RegionData(this, r);
    }

    @Override
    public void merged(Region survivor, Region victim) {
        // Sync both clocks to game-time jumps first and join without going backward.
        clock.follow(survivor.clock());
        clock.follow(victim.clock());
        if (Global.THREADS) Clock.join(survivor.clock(), victim.clock());
        // Close victim mailbox before moving so later posts reroute to the new owner.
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
        d.tickMail.close();
        RegionTicks.drainMail(d);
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

    /** Moves state for the given sections (all if null) between regions, shifting scheduled ticks between clocks. */
    private void move(RegionData from, RegionData to, LongPredicate sections) {
        if (from == to) return;
        if (from.ents.walking() || to.ents.walking()) throw new IllegalStateException("land change while a region walks its entities");
        // Drain posted tick writes while the Server thread holds both regions.
        RegionTicks.drainMail(from);
        RegionTicks.drainMail(to);
        from.tickers.removeIf(TickingBlockEntity::isRemoved);
        from.pendingTickers.removeIf(TickingBlockEntity::isRemoved);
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
            long fromNow = toggleNow(from);
            Toggles.move(from.toggles, to.toggles, sections == null ? null : t -> {
                BlockPos p = ((TorchToggleAccess) t).rustcore$pos();
                return sections.test(sectionOfBlock(p.getX(), p.getZ()));
            }, t -> ((TorchToggleAccess) t).rustcore$when(),
                (t, when) -> new net.minecraft.world.level.block.RedstoneTorchBlock.Toggle(((TorchToggleAccess) t).rustcore$pos(), when),
                fromNow, toggleNow(to) - fromNow);
        }
    }

    /** VOID never ticks, so its torch toggles use the shared global clock to keep aging while unloaded. */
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
                // Use container methods only (Lithium replaces its internal queue and nulls the vanilla field).
                List<ScheduledTick<T>> old = c.getAll().toList();
                c.removeIf(t -> true);
                for (ScheduledTick<T> t : old) c.schedule(new ScheduledTick<>(t.type(), t.pos(), t.triggerTick() + delta, t.priority(), t.subTickOrder()));
            }
            to.addContainer(pos, c);
        }
    }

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

    /** Window start: drains player tickets, tick mail, land changes, and pin updates while regions are held.
     * In a stop window, only parked regions drain mail/land and pin changes schedule a full park for the next window. */
    void windowBegin() {
        boolean full = !global.stopWindow();
        if (!Lockstep.on()) drainPlayerTickets(level);
        if (!synchronizedTicks() && SPAWN_STATE_TOTAL) spawnStateTotal();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.SPAWN_TOTAL);
        if (full) RegionTicks.drainAll(this);
        else RegionTicks.drainParked(this, global::parked);
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.MAIL);
        drain();
        if (full) pins();
        else if (pinsChanged()) global.fullParkNext("pins");
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.LAND);
    }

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

    /** Window end: ticks entity management, publishes snapshots for region ticks, and runs the audit in full windows. */
    void windowEnd() {
        ProfilerFiller p = level.getProfiler();
        p.push("rustcore-window");
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.END_PREP);
        if (!synchronizedTicks()) ((rustcore.mixin.free.FreeServerLevelAccess) level).rustcore$entityManager().tick();
        else finishTransfers();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.ENTITY_MANAGER);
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
        // Audit only in full windows so regions stopped mid-tick are not checked with half-walked lists.
        if (!global.stopWindow()) check.afterPhase(windowEntities);
        else check.reportOnly();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.END_PREP);
    }

    /** Publishes tracker buckets, mob counts, chunk views, and eligible sets for region ticks.
     * In a stop window, stopped regions keep their previous eligible set and near-chunk count until parked. */
    private void prepareRegionChunks() {
        RegionTracker.bucket(this);
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.BUCKET);
        countEntities();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.COUNT_ENTITIES);
        publishChunkView();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.END_PREP);
        eligible();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.ELIGIBLE);
        if (Carpet.SPAWN_TRACKING) Carpet.spawnWindow(this, runsNormally());
        RegionTracker.tick(this, VOID);
        RegionTracker.showMoved(this);
        quietSpawnTracker();
        if (WindowTimes.ON) WindowTimes.mark(WindowTimes.TRACKER);
    }

    private void publishChunkView() {
        if (!chunksChanged) return;
        Long2ObjectOpenHashMap<long[]> view;
        if (WindowDelta.ON) {
            // Clone the table; published section arrays are immutable so regions never see in-place edits.
            view = chunksView.clone();
            for (var i = changedChunkSections.iterator(); i.hasNext(); ) {
                long section = i.nextLong();
                LongArrayList list = chunks.get(section);
                if (list == null) view.remove(section);
                else view.put(section, list.toLongArray());
            }
            changedChunkSections.clear();
        } else {
            view = new Long2ObjectOpenHashMap<>(chunks.size());
            for (Long2ObjectMap.Entry<LongArrayList> e : chunks.long2ObjectEntrySet()) view.put(e.getLongKey(), e.getValue().toLongArray());
        }
        chunksView = view;
        chunksChanged = false;
    }

    /** Drains the spawn-distance tracker while all regions are held so concurrent mob-cap reads see an empty queue. */
    void quietSpawnTracker() {
        if (synchronizedTicks()) return;
        quietSpawnTracker(level);
    }

    static void quietSpawnTracker(ServerLevel level) {
        if (Global.THREADS && Lockstep.on()) return;
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        if (dm != null) ((rustcore.mixin.free.DistanceAccess) dm).rustcore$hasPlayersNearby(0L);
    }

    static void drainPlayerTickets(ServerLevel level) {
        if (((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager() instanceof PlayerTicketQueue q) q.rustcore$drainPlayers();
    }

    static final String PREFILTER = FreeSwitches.mode("ruby.free.prefilter", true);
    static final boolean ELIGIBLE_REUSE = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.eligibleReuse", false));
    private static volatile Boolean prefilterOk;
    private static volatile String prefilterState = "not decided";
    private static volatile boolean subclassLogged;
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

    static String prefilterReport() {
        Boolean ok = prefilterOk;
        if (Boolean.TRUE.equals(ok) && FreeSwitches.CHECK.equals(PREFILTER)) return "pre-filter on, check (differences " + prefilterMisses.get() + ")";
        return "pre-filter " + prefilterState;
    }

    /** Computes each parked region's eligible chunks (matching ServerChunkCache.tickChunks) while regions are held. */
    private void eligible() {
        long t0 = System.nanoTime();
        rustcore.mixin.free.ChunkMapAccess map = (rustcore.mixin.free.ChunkMapAccess) level.getChunkSource().chunkMap;
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        rustcore.mixin.free.DistanceAccess dmA = (rustcore.mixin.free.DistanceAccess) dm;
        rustcore.Platform platform = rustcore.Platform.get();
        boolean pre = prefilter();
        if (pre && level.getClass() != ServerLevel.class) {
            // Only ServerLevel.isNaturalSpawningAllowed is audited; subclasses use the full check.
            pre = false;
            if (!subclassLogged) {
                subclassLogged = true;
                LOG.warn("[free] eligible pre-filter off for levels of {} (only ServerLevel itself is audited)", level.getClass().getName());
            }
        }
        boolean check = pre && FreeSwitches.CHECK.equals(PREFILTER);
        boolean partial = global.stopWindow();
        for (Region r : land.regions()) {
            if (partial && !global.parked(r)) continue;
            RegionData d = (RegionData) r.game;
            Object mapBefore = map.rustcore$visibleMap();
            ChunkSnap before = WindowDelta.ON ? d.chunkSnap : null;
            ChunkSnap snap = before == null ? beginChunkSnap(d, mapBefore) : null;
            it.unimi.dsi.fastutil.longs.LongOpenHashSet set = before == null ? spareEligible(d) : null;
            int at = 0;
            for (long s : r.sections()) {
                LongArrayList l = chunks.get(s);
                if (l == null) continue;
                long[] a = l.elements();
                for (int i = 0, size = l.size(); i < size; i++) {
                    long pos = a[i];
                    boolean samePos = before != null && at < before.n && before.pos[at] == pos;
                    net.minecraft.server.level.ChunkHolder h = samePos && before.map != null && before.map == map.rustcore$visibleMap()
                        ? before.holders[at] : map.rustcore$visible(pos);
                    boolean e = false;
                    LevelChunk c = h == null ? null : h.getTickingChunk();
                    if (c != null) {
                        ChunkPos cp = c.getPos();
                        if (pre && !dmA.rustcore$hasPlayersNearby(pos)) {
                            e = platform.shouldForceTicks(dm, pos);
                            if (check) {
                                boolean old = level.isNaturalSpawningAllowed(cp) && map.rustcore$playerCloseForSpawning(cp) || platform.shouldForceTicks(dm, pos);
                                if (old != e && prefilterMisses.incrementAndGet() <= 10) LOG.warn("[free] eligible pre-filter differs at {}: old {}, new {}", cp, old, e);
                            }
                        } else {
                            boolean n = level.isNaturalSpawningAllowed(cp) && map.rustcore$playerCloseForSpawning(cp);
                            e = n || platform.shouldForceTicks(dm, pos);
                        }
                    }
                    if (snap == null && (!samePos || before.holders[at] != h || before.near[at] != e)) {
                        snap = beginChunkSnap(d, mapBefore);
                        set = spareEligible(d);
                        copyEligiblePrefix(before, at, snap, set);
                    }
                    if (snap != null) {
                        snap.add(pos, h, e);
                        if (e) set.add(pos);
                    }
                    at++;
                }
            }
            Object mapAfter = map.rustcore$visibleMap();
            if (snap == null) {
                if (at == before.n) {
                    Object token = mapAfter == mapBefore ? mapAfter : null;
                    if (before.map != token) {
                        before.map = token;
                        d.chunkSnap = before;
                    }
                    continue;
                }
                snap = beginChunkSnap(d, mapBefore);
                set = spareEligible(d);
                copyEligiblePrefix(before, at, snap, set);
            }
            snap.end(mapAfter);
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

    private static ChunkSnap beginChunkSnap(RegionData d, Object map) {
        ChunkSnap snap = d.snapSpare != null ? d.snapSpare : new ChunkSnap();
        snap.begin(map);
        return snap;
    }

    private static it.unimi.dsi.fastutil.longs.LongOpenHashSet spareEligible(RegionData d) {
        if (ELIGIBLE_REUSE && d.eligibleSpare != null) {
            d.eligibleSpare.clear();
            return d.eligibleSpare;
        }
        return new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    }

    private static void copyEligiblePrefix(ChunkSnap before, int size, ChunkSnap out, it.unimi.dsi.fastutil.longs.LongOpenHashSet set) {
        for (int i = 0; i < size; i++) {
            long pos = before.pos[i];
            boolean near = before.near[i];
            out.add(pos, before.holders[i], near);
            if (near) set.add(pos);
        }
    }

    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet spawnCounted = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private final RegionData[] spawnZones = new RegionData[25];
    private Object spawnOwners;
    private LongArrayList spawnSources = new LongArrayList();
    private LongArrayList spawnSourcesSpare = new LongArrayList();

    /** Splits vanilla's 17x17 natural-spawn chunk count around players across regions so caps sum to vanilla. */
    private void spawnChunks() {
        boolean partial = global.stopWindow();
        net.minecraft.server.level.DistanceManager dm = ((ChunkCacheAccess) level.getChunkSource()).rustcore$distanceManager();
        var players = ((rustcore.mixin.free.DistanceAccess) dm).rustcore$playersPerChunk();
        if (WindowDelta.ON) {
            Object ownerMap = owners();
            LongArrayList sources = spawnSourcesSpare;
            sources.clear();
            for (var e : players.long2ObjectEntrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) sources.add(e.getLongKey());
            }
            if (spawnOwners != ownerMap || !spawnSources.equals(sources)) {
                resetSpawnCounts();
                for (int i = 0; i < sources.size(); i++) countSpawnSquare(sources.getLong(i));
                spawnOwners = ownerMap;
                spawnSourcesSpare = spawnSources;
                spawnSources = sources;
            }
        } else {
            resetSpawnCounts();
            for (var e : players.long2ObjectEntrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) countSpawnSquare(e.getLongKey());
            }
        }
        for (Region r : land.regions()) {
            if (partial && !global.parked(r)) continue;
            RegionData d = (RegionData) r.game;
            d.nearChunks = d.nearNext;
        }
    }

    private void resetSpawnCounts() {
        for (Region r : land.regions()) ((RegionData) r.game).nearNext = 0;
        spawnCounted.clear();
    }

    private void countSpawnSquare(long source) {
        int x = ChunkPos.getX(source), z = ChunkPos.getZ(source);
        RegionData home = zoneOfChunk(x, z);
        RegionData[] near = spawnZones;
        java.util.Arrays.fill(near, null);
        int sx = (x - 8) >> 2, sz = (z - 8) >> 2;
        for (int dx = -8; dx <= 8; dx++) {
            int cx = x + dx, row = ((cx >> 2) - sx) * 5;
            for (int dz = -8; dz <= 8; dz++) {
                int cz = z + dz;
                if (!spawnCounted.add(ChunkPos.asLong(cx, cz))) continue;
                int k = row + (cz >> 2) - sz;
                RegionData d = near[k];
                if (d == null) near[k] = d = zoneOfChunk(cx, cz);
                if (d == VOID) d = home;
                if (d != VOID) d.nearNext++;
            }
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

    /** Runs all regions of this level sequentially on the Server thread. */
    public void phase(Consumer<Entity> entityTick, boolean entities) {
        if (phaseRan) return;
        phaseRan = true;
        runPhase(entityTick, entities, true, null);
    }

    public void windowEntities(Consumer<Entity> entityTick) {
        windowTick = entityTick;
        windowEntities = true;
    }

    void windowPhase(Global g) {
        if (windowStamp != server.getTickCount()) return;
        runPhase(windowEntities ? windowTick : null, windowEntities, false, g);
    }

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
        boolean more = true;
        while (more) {
            more = false;
            for (Region r : land.regions()) {
                RegionData d = (RegionData) r.game;
                if (d.phase != stamp) clock.follow(r.clock());
                if (d.phase != stamp && r.clock().tickTime() < clock.global()) {
                    if (tickRegion(d, entityTick, entities, g)) more = true;
                    else d.phase = stamp;
                }
            }
        }
        if (SPAWN_STATE_TOTAL) spawnStateTotal();
        drain();
        RegionTracker.tick(this, VOID);
        p.pop();
        phases++;
        phaseNanos += System.nanoTime() - begin;
        check.afterPhase(entities);
    }

    static final boolean SPAWN_STATE_TOTAL = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.spawnStateTotal", false));

    /** Sums per-region spawn states into ServerChunkCache.lastSpawnState while no region is ticking. */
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

    /** Counts all loaded entities per region to match vanilla mob caps; safe in stop windows because no reader yields inside createState. */
    private void countEntities() {
        it.unimi.dsi.fastutil.longs.LongSet noTick = NoTickCompat.noTickOnly(level);
        List<RegionData> regions = all();
        for (RegionData d : regions) {
            if (WindowDelta.ON) d.countWrite = d.capWrite = 0;
            else d.counted.clear();
            d.countedAt = stamp;
            if (noTick == null) d.capCounted = null;
            else if (d.capCounted == null) d.capCounted = new java.util.ArrayList<>();
            else if (!WindowDelta.ON) d.capCounted.clear();
        }
        visibleSince.clear();
        if (WindowDelta.ON) {
            windowOwners.begin(this);
            for (Entity e : level.getAllEntities()) {
                RegionData z = windowOwners.at(e);
                WindowDelta.write(z.counted, z.countWrite++, e);
                if (noTick != null && !noTick.contains(e.chunkPosition().toLong())) WindowDelta.write(z.capCounted, z.capWrite++, e);
            }
            for (RegionData d : regions) {
                WindowDelta.end(d.counted, d.countWrite);
                if (d.capCounted != null) WindowDelta.end(d.capCounted, d.capWrite);
            }
        } else if (noTick == null) {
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
        clock.follow(d.region.clock());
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
