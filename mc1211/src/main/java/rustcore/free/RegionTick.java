package rustcore.free;

import net.minecraft.util.profiling.Profiler;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import net.minecraft.world.entity.MobCategory;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import rustcore.mixin.free.ChunkCacheAccess;
import rustcore.mixin.free.ChunkMapAccess;
import rustcore.mixin.free.FreeServerLevelAccess;

/**
 * One region tick (plan section 10, "One region tick"), in the original order of the level tick:
 * <ol>
 * <li>clock;
 * <li>block ticks, then fluid ticks, limit 65,536 each, on the region's tick clock;
 * <li>shuffled spawning chunks, then simulation-ordered block ticks; the mob cap from own chunks and entities;
 * <li>broadcastChanges, then the tracker of own entities;
 * <li>block events;
 * <li>entities with the original consumer; one that stands in another region moves there and is skipped here;
 * <li>fresh block entities, then tickers.
 * </ol>
 * Packets (step 8) still run in the original connection tick, in the window, in all modes (part 1e too).
 *
 * <p>Part 1d (mode window): each numbered phase is one unit of the gate. Units are this coarse because nothing else can enter a region
 * yet; part 1e, with pool threads, needs one unit per entity, scheduled tick, chunk, block entity and block event.
 */
final class RegionTick {
    /** One ticking chunk of this tick (vanilla ServerChunkCache.ChunkAndHolder plus whether it may tick); kept in RegionData.tickingPool. */
    static final class Ticking {
        LevelChunk chunk;
        ChunkHolder holder;
        boolean eligible;
    }

    private RegionTick() {}

    /**
     * each scheduled block or fluid tick counts as progress of the region (RegionWatchdog.at), as an entity does, so a
     * long but working batch of scheduled ticks is not taken for a stall.
     */
    private static <T> java.util.function.BiConsumer<net.minecraft.core.BlockPos, T> watched(RegionData d, java.util.function.BiConsumer<net.minecraft.core.BlockPos, T> runner) {
        boolean watch = RegionWatchdog.ON, lanes = Threads.ITEM_END;
        if (!watch && !lanes) return runner;
        return (pos, t) -> {
            if (watch) RegionWatchdog.at(d, pos);
            try {
                runner.accept(pos, t);
            } finally {
                if (lanes) Threads.itemEnd(); // item 23
            }
        };
    }

    static void run(FreeLevel fl, RegionData d, Consumer<Entity> entityTick, boolean entities, Units g) {
        long begin = System.nanoTime();
        long cpuBegin = RegionReport.CPU ? RegionReport.cpuNow() : 0;
        ServerLevel level = fl.level;
        ProfilerFiller p = Profiler.get();
        Clock.Own own = d.region.clock();
        // C2: from here on, any entity that becomes visible (spawned by block ticks, block events, the players-first tick...) turns the
        // cells presence of this region tick off. The entities counted at the window are older than this.
        if (entities) rustcore.cells.Presence.unit();
        // K1 (Carpet): while /tick freeze holds the game, the original skips time, scheduled ticks, block events and the chunk ticks
        // (only broadcasts); entities and block entities test the freeze themselves.
        boolean frozen = !fl.runsNormally();
        p.push("blockTicks");
        unit(g, d, "blockTicks", () -> {
            // fix: tick writes posted by threads that could not touch this region (RegionTicks mailbox), in post order, before the collect.
            RegionTicks.drainMail(d);
            if (!fl.synchronizedTicks()) fl.advanceClock(d, frozen);
            d.handlingTick = true;
            if (!frozen && !level.isDebug() && fl.blockTicks.runner != null) d.blockTicks.tick(own.tickTime(), 65536, watched(d, (pos, block) -> {
                if (ModLanes.needsServer(block)) {
                    var runner = fl.blockTicks.runner;
                    ModLanes.enqueue(() -> {
                        if (level.hasChunkAt(pos)) runner.accept(pos, block);
                    });
                } else {
                    ModLanes.work(block);
                    RuntimeDetect.enterWork(block);
                    try {
                        fl.blockTicks.runner.accept(pos, block);
                    } catch (Throwable ex) {
                        if (!RuntimeDetect.handleWorkException(ex, d, "blockTicks", block)) throw ex;
                    }
                }
            }));
        });
        p.popPush("fluidTicks");
        unit(g, d, "fluidTicks", () -> {
            RegionTicks.drainMail(d);
            if (!frozen && !level.isDebug() && fl.fluidTicks.runner != null) d.fluidTicks.tick(own.tickTime(), 65536, watched(d, (pos, fluid) -> {
                if (ModLanes.needsServer(fluid)) {
                    var runner = fl.fluidTicks.runner;
                    ModLanes.enqueue(() -> {
                        if (level.hasChunkAt(pos)) runner.accept(pos, fluid);
                    });
                } else {
                    ModLanes.work(fluid);
                    RuntimeDetect.enterWork(fluid);
                    try {
                        fl.fluidTicks.runner.accept(pos, fluid);
                    } catch (Throwable ex) {
                        if (!RuntimeDetect.handleWorkException(ex, d, "fluidTicks", fluid)) throw ex;
                    }
                }
            }));
        });
        if (!fl.synchronizedTicks()) {
            p.popPush("chunks");
            unit(g, d, "chunks", () -> chunks(fl, d, own, frozen));
            p.popPush("tracker");
            unit(g, d, "tracker", () -> RegionTracker.tick(fl, d));
        }
        p.popPush("blockEvents");
        unit(g, d, "blockEvents", () -> {
            if (!frozen) blockEvents(fl, d);
        });
        d.handlingTick = false;
        if (entities) {
            p.popPush("entities");
            unit(g, d, "entities", () -> {
                entities(fl, d, entityTick);
                // The lockstep hash (test only, -Druby.ordered.hash): a lone region holds the whole level, like the original loop.
                // inside the unit, before the region is let go, so no chunk step changes the level between the entity
                // list and the blocks it reads (test mode only: the region is held while the hash is written).
                if (rustcore.ordered.WorldHash.ON && fl.random.sole) rustcore.ordered.WorldHash.tick(level);
            });
            p.popPush("blockEntities");
            unit(g, d, "blockEntities", () -> blockEntities(fl, d));
        }
        p.pop();
        d.ticks++;
        long took = System.nanoTime() - begin;
        d.nanos += took;
        RegionReport.ticked(d, took, RegionReport.CPU && cpuBegin >= 0 ? RegionReport.cpuNow() - cpuBegin : -1);
    }

    private static void unit(Units g, RegionData d, String phase, Runnable body) {
        if (RegionWatchdog.ON) RegionWatchdog.phase(d, phase);
        if (g == null) body.run();
        else g.unit(body);
    }

    private static void chunks(FreeLevel fl, RegionData d, Clock.Own own, boolean frozen) {
        ServerLevel level = fl.level;
        ServerChunkCache cache = level.getChunkSource();
        ChunkMapAccess map = (ChunkMapAccess) cache.chunkMap;
        ChunkCacheAccess ca = (ChunkCacheAccess) cache;
        DistanceManager dm = ca.rustcore$distanceManager();
        boolean free = Global.THREADS;
        long time = own.shown();
        long passed = time - d.lastInhabited;
        d.lastInhabited = time;
        if (level.isDebug()) return;
        if (frozen) {
            frozenChunks(fl, d, map);
            return;
        }
        ChunkTickCompat.startChunks(level);
        // As Lithium alloc.chunk_ticking: the list (and here its entries) is kept between ticks; the content and its order are the same.
        ArrayList<Ticking> list = d.tickingList;
        list.clear();
        list.ensureCapacity(Math.max(16, d.lastChunks));
        // The mob cap's chunk count, as the original's getNaturalSpawnChunkCount, counted on the Server thread before the regions tick.
        int spawnChunks = d.nearChunks;
        boolean noTick = NoTickCompat.BROADCAST;
        if (free) {
            // Part 1e: the chunk lists and which chunks may tick were published by the window; regions never call hasPlayersNearby.
            it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<long[]> view = fl.chunksView;
            it.unimi.dsi.fastutil.longs.LongOpenHashSet eligible = d.eligible;
            // The window's eligible() walked the same lists in the same order and read the same holders: an entry is used while this walk
            // meets its position at its index (then its bit is eligible.contains(p)), its holder while visibleChunkMap is the same object
            // (then it is what getVisibleChunkIfPresent returns now). From the first position that differs on, the lookups as before.
            ChunkSnap snap = d.chunkSnap;
            int at = 0, n = snap == null ? 0 : snap.n;
            long[] sp = n == 0 ? null : snap.pos;
            for (long s : d.region.sections()) {
                long[] l = view.get(s);
                if (l == null) continue;
                for (long p : l) {
                    ChunkHolder h;
                    boolean e;
                    if (at < n && sp[at] == p) {
                        h = map.rustcore$visibleMap() == snap.map ? snap.holders[at] : map.rustcore$visible(p);
                        e = snap.near[at];
                        at++;
                    } else {
                        n = 0;
                        h = map.rustcore$visible(p);
                        e = h != null && eligible.contains(p);
                    }
                    if (h == null) continue;
                    LevelChunk c = h.getTickingChunk();
                    if (c == null) {
                        // C1 (NoTickCompat): with C2ME notickvd the original list also holds FULL no-tick chunks, only to broadcast them.
                        if (noTick && (c = NoTickCompat.accessible(h)) != null) add(d, list, c, h, false);
                        continue;
                    }
                    add(d, list, c, h, e);
                }
            }
        } else {
            for (long s : d.region.sections()) {
                LongArrayList l = fl.chunks.get(s);
                if (l == null) continue;
                for (int i = 0; i < l.size(); i++) {
                    ChunkHolder h = map.rustcore$visible(l.getLong(i));
                    if (h == null) continue;
                    LevelChunk c = h.getTickingChunk();
                    if (c == null) {
                        if (noTick && (c = NoTickCompat.accessible(h)) != null) add(d, list, c, h, false);
                        continue;
                    }
                    ChunkPos pos = c.getPos();
                    boolean candidate = fl.spawnRank(pos.toLong()) != Integer.MAX_VALUE;
                    add(d, list, c, h, candidate && (map.rustcore$closeInternal(pos)
                        || rustcore.Platform.get().shouldForceTicks(dm, pos.toLong())));
                }
            }
        }
        d.lastChunks = list.size();
        d.chunks += list.size();
        // Broadcast-only entries consume no draws.
        var candidates = d.candidates;
        candidates.clear();
        for (Ticking t : list) if (t.eligible) candidates.add(t);
        // Preserve the distance-manager encounter order within each independently shuffled region.
        candidates.sort(java.util.Comparator.comparingInt(t -> fl.spawnRank(t.chunk.getPos().toLong())));
        NaturalSpawner.SpawnState state = NaturalSpawner.createState(spawnChunks, d.countedAt == fl.stamp ? (d.capCounted != null ? d.capCounted : d.counted) : d.ents.values(), (pos, consumer) -> {
            ChunkHolder h = map.rustcore$visible(pos);
            if (h != null) { LevelChunk c = h.getFullChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).orElse(null); if (c != null) consumer.accept(c); }
        }, new LocalMobCapCalculator(cache.chunkMap));
        // R1: the level's lastSpawnState is set in the window from all regions (FreeLevel.spawnStateTotal), not by each region here.
        if (FreeLevel.SPAWN_STATE_TOTAL) d.spawnState = state;
        else ca.rustcore$lastSpawnState(state);
        boolean spawning = level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING);
        int randomTicks = level.getGameRules().getInt(GameRules.RULE_RANDOMTICKING);
        boolean enemies = ca.rustcore$spawnEnemies(), friendlies = ca.rustcore$spawnFriendlies();
        List<MobCategory> categories = spawning && (enemies || friendlies)
            ? NaturalSpawner.getFilteredSpawningCategories(state, friendlies, enemies, time % 400L == 0L)
            : List.of();
        net.minecraft.Util.shuffle(candidates, level.random);
        // K2: whether this unit holds the STOP for Carpet's spawn tracking (taken at the first spawnForChunk that sees tracking on).
        boolean trackingStop = false;
        for (Ticking t : candidates) {
            LevelChunk c = t.chunk;
            ChunkPos pos = c.getPos();
            if (RegionWatchdog.ON) RegionWatchdog.at(d, pos);
            c.incrementInhabitedTime(passed);
            if (dm.inEntityTickingRange(pos.toLong())) level.tickThunder(c);
            if (!categories.isEmpty() && level.canSpawnEntitiesInChunk(pos)) {
                // K2: tested per call (a command of this unit may start tracking). Carpet's spawn tracking writes shared statics in
                // spawnForChunk: this region takes the STOP (all other regions of all levels parked, in the Gate's graph, held until this
                // unit ends) and puts this level's cycle into the statics. Diagnostics only, so the cost of the STOP is accepted.
                if (Carpet.tracking()) {
                    if (!trackingStop) {
                        Threads.stopAll("carpet spawn tracking");
                        trackingStop = true;
                    }
                    Carpet.enterSpawn(fl, d);
                    NaturalSpawner.spawnForChunk(level, c, state, categories);
                } else {
                    NaturalSpawner.spawnForChunk(level, c, state, categories);
                }
            }
        }
        candidates.clear();
        for (Ticking t : list) {
            if (fl.blockRank(t.chunk.getPos().toLong()) != Integer.MAX_VALUE && t.holder.getTickingChunk() == t.chunk)
                candidates.add(t);
        }
        candidates.sort(java.util.Comparator.comparingInt(t -> fl.blockRank(t.chunk.getPos().toLong())));
        for (Ticking t : candidates) {
            if (RegionWatchdog.ON) RegionWatchdog.at(d, t.chunk.getPos());
            level.tickChunk(t.chunk, randomTicks);
        }
        var changed = ((ChunkCacheAccess) fl.level.getChunkSource()).rustcore$changed();
        for (Ticking t : list) if (changed.remove(t.holder)) t.holder.broadcastChanges(t.chunk);
        candidates.clear();
        // Nothing of this tick stays reachable from the kept list and entries (chunks unloaded meanwhile can go).
        for (Ticking t : list) {
            t.chunk = null;
            t.holder = null;
        }
        list.clear();
    }

    /**
     * A frozen region drains pending broadcasts without advancing the shuffle stream.
     */
    private static void frozenChunks(FreeLevel fl, RegionData d, ChunkMapAccess map) {
        ArrayList<Ticking> list = d.tickingList;
        list.clear();
        if (Global.THREADS) {
            it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<long[]> view = fl.chunksView;
            for (long s : d.region.sections()) {
                long[] l = view.get(s);
                if (l == null) continue;
                for (long p : l) {
                    ChunkHolder h = map.rustcore$visible(p);
                    LevelChunk c = h == null ? null : h.getTickingChunk();
                    if (c != null) add(d, list, c, h, false);
                }
            }
        } else {
            for (long s : d.region.sections()) {
                LongArrayList l = fl.chunks.get(s);
                if (l == null) continue;
                for (int i = 0; i < l.size(); i++) {
                    ChunkHolder h = map.rustcore$visible(l.getLong(i));
                    LevelChunk c = h == null ? null : h.getTickingChunk();
                    if (c != null) add(d, list, c, h, false);
                }
            }
        }
        var changed = ((ChunkCacheAccess) fl.level.getChunkSource()).rustcore$changed();
        for (Ticking t : list) if (changed.remove(t.holder)) t.holder.broadcastChanges(t.chunk);
        for (Ticking t : list) {
            t.chunk = null;
            t.holder = null;
        }
        list.clear();
    }

    private static void add(RegionData d, ArrayList<Ticking> list, LevelChunk c, ChunkHolder h, boolean eligible) {
        int i = list.size();
        Ticking[] pool = d.tickingPool;
        if (i == pool.length) d.tickingPool = pool = java.util.Arrays.copyOf(pool, Math.max(16, i * 2));
        Ticking t = pool[i];
        if (t == null) pool[i] = t = new Ticking();
        t.chunk = c;
        t.holder = h;
        t.eligible = eligible;
        list.add(t);
    }

    private static void blockEvents(FreeLevel fl, RegionData d) {
        if (d.events.isEmpty()) return;
        ServerLevel level = fl.level;
        d.eventsAgain.clear();
        while (!d.events.isEmpty()) {
            BlockEventData e = d.events.removeFirst();
            if (RegionWatchdog.ON) RegionWatchdog.at(d, e);
            if (level.shouldTickBlocksAt(e.pos())) {
                if (ModLanes.needsServer(e.block())) ModLanes.enqueue(() -> {
                    if (level.hasChunkAt(e.pos())) fireEvent(fl, e);
                });
                else fireEvent(fl, e);
            } else {
                d.eventsAgain.add(e);
            }
        }
        d.events.addAll(d.eventsAgain);
    }

    private static void fireEvent(FreeLevel fl, BlockEventData e) {
        ModLanes.work(e.block());
        RuntimeDetect.enterWork(e.block());
        try {
            if (((FreeServerLevelAccess) fl.level).rustcore$doBlockEvent(e)) {
                BlockPos pos = e.pos();
                fl.server.getPlayerList().broadcast((Player) null, pos.getX(), pos.getY(), pos.getZ(), 64.0D,
                        fl.level.dimension(), new ClientboundBlockEventPacket(pos, e.block(), e.paramA(), e.paramB()));
            }
        } catch (Throwable ex) {
            if (!RuntimeDetect.handleWorkException(ex, RegionData.current(), "blockEvents", e.block())) throw ex;
        }
    }

    private static void runEntity(FreeLevel fl, Consumer<Entity> tick, Entity entity) {
        if (ModLanes.needsServer(entity)) {
            ModLanes.enqueue(() -> {
                if (!entity.isRemoved() && entity.level() == fl.level && ((FreeEntity) entity).rustcore$zone() != null)
                    tick.accept(entity);
            });
        } else {
            ModLanes.work(entity);
            RuntimeDetect.enterWork(entity);
            try {
                tick.accept(entity);
            } catch (Throwable ex) {
                if (!RuntimeDetect.handleWorkException(ex, RegionData.current(), "entities", entity)) throw ex;
            }
        }
    }

    private static void entities(FreeLevel fl, RegionData d, Consumer<Entity> entityTick) {
        // Lockstep shares a serial across a level. Independent ticks each have their own.
        int now = Global.THREADS ? d.serial : fl.stamp;
        if (d.cellTally != null && Global.THREADS && !fl.synchronizedTicks() && d.ents.size() >= 2 * rustcore.cells.Cells.MIN) {
            cells(fl, d, entityTick, now);
            return;
        }
        // Ordered parallel (off by default, a constant): the region's look-ahead window and per-tick flip.
        if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.loopStart(d, d.ents.values());
        try {
        d.ents.forEach(e -> {
            FreeEntity f = (FreeEntity) e;
            // Moved to another region or out of every list while this walk ran over the old copy.
            if (f.rustcore$zone() != d) return;
            RegionData at = fl.zoneOf(e);
            if (at != d) {
                // The original ticks every entity once per tick. If its new region already ran in this phase (modes turn and window: one
                // thread, regions one after another), it ticks here, like one that crosses during its own tick, and moves after the tick.
                // A parallel destination may already have finished its walk. Keep the source
                // turn under both owners, then transfer with the shared level serial.
                if (fl.synchronizedTicks()) Threads.touch(at);
                else if (Global.THREADS || at.ranAt != fl.stamp || f.rustcore$looped() == now) {
                    fl.transfer(e, d, at);
                    d.transfersBefore++;
                    return;
                }
            }
            if (f.rustcore$looped() == now) {
                d.again++;
                return;
            }
            f.rustcore$looped(now);
            if (RegionWatchdog.ON) RegionWatchdog.at(d, e);
            if (SelfTest.ON) SelfTest.trap(d, e);
            if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.before(e);
            try {
                runEntity(fl, entityTick, e);
            } finally {
                if (Threads.ITEM_END) Threads.itemEnd(); // item 23: saved data lanes taken by this entity's tick
            }
            d.entities++;
            if (f.rustcore$zone() == d && !e.isRemoved()) {
                RegionData after = fl.zoneOf(e);
                if (after != d) {
                    fl.transfer(e, d, after);
                    d.transfersAfter++;
                }
            }
        });
        } finally {
            if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.loopEnd(d);
        }
    }

    /**
     * -Druby.cells=on in mode free (rustcore.region.FreeCells): the same walk, but first the list of this tick is made (moves to other
     * regions before the tick as above), then the entities are ticked in cells on several pool threads, then the moves after the tick, in
     * the order of the list, on this thread. A region too small to cut ticks the list in order here.
     */
    private static void cells(FreeLevel fl, RegionData d, Consumer<Entity> entityTick, int now) {
        List<Entity> todo = new ArrayList<>(d.ents.size());
        d.ents.forEach(e -> {
            FreeEntity f = (FreeEntity) e;
            if (f.rustcore$zone() != d) return;
            RegionData at = fl.zoneOf(e);
            if (at != d) {
                fl.transfer(e, d, at);
                d.transfersBefore++;
                return;
            }
            if (f.rustcore$looped() == now) {
                d.again++;
                return;
            }
            f.rustcore$looped(now);
            todo.add(e);
        });
        // An entity that left the region meanwhile (removed, or moved by a command) is skipped, as the walk above skips it.
        // C6: so is one that an earlier entity of this tick put on another region's land (teleport, setPos): the walk above transfers it
        // at its turn and does not tick it. Here it is transferred by the loop after the tick, on this thread.
        Consumer<Entity> tick = e -> {
            if (((FreeEntity) e).rustcore$zone() == d && fl.zoneOf(e) == d) {
                // cells run on several threads, so their progress goes to a counter of its own (RegionWatchdog.stepsOf).
                if (RegionWatchdog.ON) d.cellSteps.increment();
                runEntity(fl, entityTick, e);
            }
        };
        int b = rustcore.region.FreeCells.BORDER;
        Pins pinned = fl.cellPins;
        java.util.function.Predicate<Entity> nearBorder = e -> {
            int x = e.getBlockX(), z = e.getBlockZ();
            // Pinning with cells off: an entity whose root vehicle stands in a pinned section stays on this thread.
            if (pinned != null) {
                // M9: a mod's getRootVehicle may throw; then the entity stays on this thread.
                Entity root;
                try {
                    root = e.getRootVehicle();
                } catch (Throwable t) {
                    return true;
                }
                if (root == null || pinned.pinned(FreeLevel.sectionOfBlock(root.getBlockX(), root.getBlockZ()))) return true;
            }
            return fl.zoneAt(x + b, z) != d || fl.zoneAt(x - b, z) != d || fl.zoneAt(x, z + b) != d || fl.zoneAt(x, z - b) != d || fl.zoneAt(x + b, z + b) != d
                || fl.zoneAt(x - b, z + b) != d || fl.zoneAt(x + b, z - b) != d || fl.zoneAt(x - b, z - b) != d;
        };
        java.util.function.Predicate<net.minecraft.world.phys.AABB> inside = box -> {
            int x0 = net.minecraft.util.Mth.floor(box.minX), x1 = net.minecraft.util.Mth.floor(box.maxX), z0 = net.minecraft.util.Mth.floor(box.minZ), z1 = net.minecraft.util.Mth.floor(box.maxZ);
            for (int x = x0; ; x = Math.min(x + 16, x1)) {
                for (int z = z0; ; z = Math.min(z + 16, z1)) {
                    if (fl.zoneAt(x, z) != d) return false;
                    if (z == z1) break;
                }
                if (x == x1) break;
            }
            return true;
        };
        // What a search can see on this land: every loaded entity, not only the tick list (entities in loaded chunks that do not tick
        // entities, and those already ticked this round). The window counted them for the mob cap; this tick's list is added for those
        // that came since. Part 1e: a region may tick several times between two windows, and an entity added in an earlier of these
        // ticks to a loaded chunk that does not tick entities is in neither list, so everything that became visible (or left the tick
        // lists while staying visible) since the window is added too (FreeLevel.visibleSince). Additions after this region tick began
        // also turn the presence off (Presence.unit, CHANGES). Without a count of this window the complete set is not known (d.ents
        // lacks the entities of chunks that do not tick entities), so the presence never answers absent.
        List<Entity> visible = null;
        if (d.countedAt == fl.stamp) {
            visible = new ArrayList<>(todo);
            visible.addAll(d.counted);
            for (Entity e : fl.visibleSince) if (!e.isRemoved()) visible.add(e);
        }
        if (!rustcore.region.FreeCells.run(fl.level, todo, visible, tick, d.ideal, d.random, nearBorder, inside, d.cellTally)) {
            for (Entity e : todo) tick.accept(e);
        }
        d.entities += todo.size();
        for (Entity e : todo) {
            if (((FreeEntity) e).rustcore$zone() != d || e.isRemoved()) continue;
            RegionData after = fl.zoneOf(e);
            if (after != d) {
                fl.transfer(e, d, after);
                d.transfersAfter++;
            }
        }
    }

    private static void blockEntities(FreeLevel fl, RegionData d) {
        ServerLevel level = fl.level;
        if (!d.pendingFresh.isEmpty()) {
            d.fresh.addAll(d.pendingFresh);
            d.pendingFresh.clear();
        }
        d.tickingBlockEntities = true;
        try {
            if (!d.fresh.isEmpty()) {
                // Copy: onLoad may add fresh block entities again, which then wait for the next tick, as in the original.
                List<BlockEntity> now = new ArrayList<>(d.fresh);
                d.fresh.clear();
                for (BlockEntity be : now) {
                    if (ModLanes.needsServer(be)) ModLanes.enqueue(() -> {
                        if (!be.isRemoved() && be.getLevel() == level) rustcore.Platform.get().onLoad(be);
                    });
                    else {
                        ModLanes.work(be);
                        RuntimeDetect.enterWork(be);
                        try {
                            rustcore.Platform.get().onLoad(be);
                        } catch (Throwable ex) {
                            if (!RuntimeDetect.handleWorkException(ex, d, "blockEntities.onLoad", be)) throw ex;
                        }
                    }
                }
            }
            if (!d.pendingTickers.isEmpty()) {
                d.tickers.addAll(d.pendingTickers);
                d.pendingTickers.clear();
            }
            Iterator<TickingBlockEntity> it = d.tickers.iterator();
            // 1.21: Level.tickBlockEntities tests /tick freeze itself (removed tickers still leave the list while frozen).
            boolean runs = fl.runsNormally();
            while (it.hasNext()) {
                TickingBlockEntity t = it.next();
                if (t.isRemoved()) it.remove();
                else {
                    // Canary / Radium / Lithium (block_entity_ticking.sleeping, shouldTickBlockPosFilterNull): a sleeping ticker has no
                    // position and is skipped. Without those mods getPos() is never null, so this is the original test.
                    BlockPos p = t.getPos();
                    if (runs && p != null && level.shouldTickBlocksAt(p)) {
                        if (RegionWatchdog.ON) RegionWatchdog.at(d, t);
                        try {
                            RuntimeDetect.enterWork(t);
                            t.tick();
                        } catch (Throwable ex) {
                            if (!RuntimeDetect.handleWorkException(ex, d, "blockEntities.tick", t)) throw ex;
                        } finally {
                            if (Threads.ITEM_END) Threads.itemEnd(); // item 23
                        }
                    }
                }
            }
        } finally {
            d.tickingBlockEntities = false;
        }
    }
}
