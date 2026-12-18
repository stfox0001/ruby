package rustcore.free;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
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

/** Runs a region's tick in vanilla order: scheduled ticks, chunks, tracking, block events, entities, block entities.
 * Free mode may yield only at safe item boundaries. */
final class RegionTick {
    static final class Ticking {
        LevelChunk chunk;
        ChunkHolder holder;
        boolean eligible;
    }

    private RegionTick() {}

    /** Tracks watchdog/report progress; never yield between collecting and running due ticks or an unload can drop them. */
    private static <T> java.util.function.BiConsumer<net.minecraft.core.BlockPos, T> watched(RegionData d, int kind, java.util.function.BiConsumer<net.minecraft.core.BlockPos, T> runner) {
        boolean watch = RegionWatchdog.ON, lanes = Threads.ITEM_END, rep = RegionReport.ON;
        if (!watch && !lanes && !rep) return runner;
        return (pos, t) -> {
            if (watch) RegionWatchdog.at(d, pos);
            long t0 = rep ? System.nanoTime() : 0;
            try {
                runner.accept(pos, t);
            } finally {
                if (lanes) Threads.itemEnd();
                if (rep) RegionReport.item(d, kind, System.nanoTime() - t0, t);
            }
        };
    }

    static void run(FreeLevel fl, RegionData d, Consumer<Entity> entityTick, boolean entities, Units g) {
        long begin = System.nanoTime();
        long cpuBegin = RegionReport.CPU ? RegionReport.cpuNow() : 0;
        RegionThread yt = RegionThread.YIELD && g instanceof RegionThread rt && !Lockstep.on() && !rt.scheduler.lockstep && !fl.synchronizedTicks() ? rt : null;
        ServerLevel level = fl.level;
        ProfilerFiller p = level.getProfiler();
        Clock.Own own = d.region.clock();
        if (entities) rustcore.cells.Presence.unit();
        // Carpet freeze skips time, scheduled ticks, block events, and chunk ticks (only broadcasts run).
        boolean frozen = !fl.runsNormally();
        p.push("blockTicks");
        unit(g, d, "blockTicks", () -> {
            RegionTicks.drainMail(d);
            if (!fl.synchronizedTicks()) fl.advanceClock(d, frozen);
            d.handlingTick = true;
            if (!frozen && fl.blockTicks.runner != null) d.blockTicks.tick(own.tickTime(), 65536, watched(d, RegionReport.ITEM_BLOCK_TICK, (pos, block) -> {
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
            if (!frozen && fl.fluidTicks.runner != null) d.fluidTicks.tick(own.tickTime(), 65536, watched(d, RegionReport.ITEM_FLUID_TICK, (pos, fluid) -> {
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
            unit(g, d, "chunks", () -> chunks(fl, d, own, frozen, yt));
            p.popPush("tracker");
            unit(g, d, "tracker", () -> RegionTracker.tick(fl, d));
        }
        p.popPush("blockEvents");
        unit(g, d, "blockEvents", () -> {
            if (!frozen) blockEvents(fl, d, yt);
        });
        d.handlingTick = false;
        if (entities) {
            p.popPush("entities");
            unit(g, d, "entities", () -> {
                entities(fl, d, entityTick, yt);
                if (rustcore.ordered.WorldHash.ON && fl.random.sole) rustcore.ordered.WorldHash.tick(level);
            });
            p.popPush("blockEntities");
            if (!frozen || !fl.synchronizedTicks()) unit(g, d, "blockEntities", () -> blockEntities(fl, d));
        }
        p.pop();
        long took = System.nanoTime() - begin;
        // Synchronize counters with Server-thread report readers because a window STOP can run after the last unit releases.
        synchronized (d) {
            d.ticks++;
            d.nanos += took;
            RegionReport.ticked(d, took, RegionReport.CPU && cpuBegin >= 0 ? RegionReport.cpuNow() - cpuBegin : -1);
        }
    }

    private static void unit(Units g, RegionData d, String phase, Runnable body) {
        if (RegionWatchdog.ON) RegionWatchdog.phase(d, phase);
        if (g == null) body.run();
        else g.unit(body);
    }

    private static boolean yieldPoint(RegionThread yt, RegionData d) {
        return yt != null && d.region.wanted != 0 && yt.yieldItem(d, Gate.WANT_ANY);
    }

    private static void chunks(FreeLevel fl, RegionData d, Clock.Own own, boolean frozen, RegionThread yt) {
        ServerLevel level = fl.level;
        ServerChunkCache cache = level.getChunkSource();
        ChunkMapAccess map = (ChunkMapAccess) cache.chunkMap;
        ChunkCacheAccess ca = (ChunkCacheAccess) cache;
        DistanceManager dm = ca.rustcore$distanceManager();
        boolean free = Global.THREADS;
        long time = own.shown();
        long passed = time - d.lastInhabited;
        d.lastInhabited = time;
        if (frozen) {
            frozenChunks(fl, d, map);
            return;
        }
        ChunkTickCompat.startChunks(level);
        // As Lithium alloc.chunk_ticking: the list (and here its entries) is kept between ticks; the content and its order are the same.
        ArrayList<Ticking> list = d.tickingList;
        list.clear();
        list.ensureCapacity(Math.max(16, d.lastChunks));
        int spawnChunks = d.nearChunks;
        boolean noTick = NoTickCompat.BROADCAST;
        if (free) {
            // Free mode uses window-published chunk views and eligibility snapshots; regions never call hasPlayersNearby.
            it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<long[]> view = fl.chunksView;
            it.unimi.dsi.fastutil.longs.LongOpenHashSet eligible = d.eligible;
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
                    boolean near = level.isNaturalSpawningAllowed(pos) && map.rustcore$playerCloseForSpawning(pos);
                    add(d, list, c, h, near || rustcore.Platform.get().shouldForceTicks(dm, pos.toLong()));
                }
            }
        }
        d.lastChunks = list.size();
        d.chunks += list.size();
        NaturalSpawner.SpawnState state = NaturalSpawner.createState(spawnChunks, d.countedAt == fl.stamp ? (d.capCounted != null ? d.capCounted : d.counted) : d.ents.values(), (pos, consumer) -> {
            ChunkHolder h = map.rustcore$visible(pos);
            if (h != null) h.getFullChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).ifSuccess(consumer);
        }, new LocalMobCapCalculator(cache.chunkMap));
        if (FreeLevel.SPAWN_STATE_TOTAL) d.spawnState = state;
        else ca.rustcore$lastSpawnState(state);
        boolean spawning = level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING);
        boolean enemies = ca.rustcore$spawnEnemies(), friendlies = ca.rustcore$spawnFriendlies();
        boolean trackingStop = false;
        // RegionRandom selects the region stream or the shared level sequence for a lone region.
        ChunkOrder.shuffle(list, level.random::nextInt);
        int randomTicks = level.getGameRules().getInt(GameRules.RULE_RANDOMTICKING);
        boolean persistent = time % 400L == 0L;
        // Set once this walk gave its unit back (yieldPoint). The list, the spawn state and the shuffle are this thread's own, but
        // a Server thread step may have run for this region meanwhile: a chunk that is no longer ticking (status down, unloaded) is skipped
        // from then on, as the original would not have listed it, and an unloaded one is not broadcast.
        boolean yielded = false;
        for (Ticking t : list) {
            if (!t.eligible) continue;
            LevelChunk c = t.chunk;
            if (yielded && t.holder.getTickingChunk() != c) continue;
            ChunkPos pos = c.getPos();
            if (RegionWatchdog.ON) RegionWatchdog.at(d, pos);
            long item0 = RegionReport.ON ? System.nanoTime() : 0;
            c.incrementInhabitedTime(passed);
            if (spawning && (enemies || friendlies) && level.getWorldBorder().isWithinBounds(pos)) {
                // Carpet spawn tracking writes shared statics, so take the global STOP for this unit.
                if (Carpet.tracking()) {
                    if (!trackingStop) {
                        Threads.stopAll("carpet spawn tracking");
                        trackingStop = true;
                    }
                    Carpet.enterSpawn(fl, d);
                    NaturalSpawner.spawnForChunk(level, c, state, friendlies, enemies, persistent);
                } else {
                    NaturalSpawner.spawnForChunk(level, c, state, friendlies, enemies, persistent);
                }
            }
            if (level.shouldTickBlocksAt(pos.toLong())) level.tickChunk(c, randomTicks);
            if (RegionReport.ON) RegionReport.item(d, RegionReport.ITEM_CHUNK, System.nanoTime() - item0, pos);
            if (yieldPoint(yt, d)) yielded = true;
        }
        for (Ticking t : list) {
            if (yielded && !((rustcore.mixin.free.LateAccess) t.chunk).rustcore$loaded()) continue;
            t.holder.broadcastChanges(t.chunk);
        }
        for (Ticking t : list) {
            t.chunk = null;
            t.holder = null;
        }
        list.clear();
    }

    /**
     * Frozen tickChunks: holders in their original order, each with a ticking chunk
     * broadcast; nothing else (the inhabited-time stamp was taken before, as the original takes it before its isDebug test).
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
                    if (c == null && h != null && NoTickCompat.BROADCAST) c = NoTickCompat.accessible(h);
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
                    if (c == null && h != null && NoTickCompat.BROADCAST) c = NoTickCompat.accessible(h);
                    if (c != null) add(d, list, c, h, false);
                }
            }
        }
        for (Ticking t : list) t.holder.broadcastChanges(t.chunk);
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

    /** Fires queued block events, yielding after each; events in non-ticking chunks stay queued. */
    private static void blockEvents(FreeLevel fl, RegionData d, RegionThread yt) {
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
                else {
                    if (RegionReport.ON) {
                        long t0 = System.nanoTime();
                        fireEvent(fl, e);
                        RegionReport.item(d, RegionReport.ITEM_BLOCK_EVENT, System.nanoTime() - t0, e);
                    } else fireEvent(fl, e);
                    yieldPoint(yt, d);
                }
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

    /** Ticks this region's entities, transferring cross-region movers and yielding after each item.
     * Ents copies on write during iteration and land changes wait for tick end, so concurrent edits stay safe. */
    private static void entities(FreeLevel fl, RegionData d, Consumer<Entity> entityTick, RegionThread yt) {
        int now = Global.THREADS ? d.serial : fl.stamp;
        if (d.cellTally != null && Global.THREADS && !fl.synchronizedTicks() && d.ents.size() >= 2 * rustcore.cells.Cells.MIN) {
            if (yt != null) yt.waveYield = () -> yieldPoint(yt, d);
            try {
                cells(fl, d, entityTick, now);
            } finally {
                if (yt != null) yt.waveYield = null;
            }
            return;
        }
        if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.loopStart(d, d.ents.values());
        try {
        d.ents.forEach(e -> {
            FreeEntity f = (FreeEntity) e;
            if (f.rustcore$zone() != d) return;
            RegionData at = fl.zoneOf(e);
            if (at != d) {
                // Match vanilla once-per-tick semantics: in lockstep hold both owners and tick here; otherwise transfer before ticking.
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
            long item0 = RegionReport.ON ? System.nanoTime() : 0;
            try {
                runEntity(fl, entityTick, e);
            } finally {
                if (Threads.ITEM_END) Threads.itemEnd();
                if (RegionReport.ON) RegionReport.item(d, RegionReport.ITEM_ENTITY, System.nanoTime() - item0, e);
            }
            d.entities++;
            if (f.rustcore$zone() == d && !e.isRemoved()) {
                RegionData after = fl.zoneOf(e);
                if (after != d) {
                    fl.transfer(e, d, after);
                    d.transfersAfter++;
                }
            }
            yieldPoint(yt, d);
        });
        } finally {
            if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.loopEnd(d);
        }
    }

    /** Parallel cell-based entity ticking for large regions in free mode. */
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
        Consumer<Entity> tick = e -> {
            if (((FreeEntity) e).rustcore$zone() == d && fl.zoneOf(e) == d) {
                if (RegionWatchdog.ON) d.cellSteps.increment();
                runEntity(fl, entityTick, e);
            }
        };
        int b = rustcore.region.FreeCells.BORDER;
        Pins pinned = fl.cellPins;
        java.util.function.Predicate<Entity> nearBorder = e -> {
            int x = e.getBlockX(), z = e.getBlockZ();
            if (pinned != null) {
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
        // Combine tick list, window entity count, and visibleSince so cell searches never miss non-ticking loaded entities.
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

    /** Block-entity ticking stays one non-yielding unit; verify the full chunk is still loaded without loading it. */
    private static boolean hasLoadedTickerChunk(ServerLevel level, BlockPos p) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(p.getX() >> 4, p.getZ() >> 4);
        return chunk != null && ((rustcore.mixin.free.LateAccess) chunk).rustcore$loaded();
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
            // 1.20.6: Level.tickBlockEntities tests /tick freeze itself (removed tickers still leave the list while frozen).
            boolean runs = fl.runsNormally();
            while (it.hasNext()) {
                TickingBlockEntity t = it.next();
                if (t.isRemoved()) it.remove();
                else {
                    // Sleeping tickers (Canary/Radium/Lithium) return null pos and must be skipped.
                    BlockPos p = t.getPos();
                    if (runs && p != null && level.shouldTickBlocksAt(p) && hasLoadedTickerChunk(level, p)) {
                        if (RegionWatchdog.ON) RegionWatchdog.at(d, t);
                        long item0 = RegionReport.ON ? System.nanoTime() : 0;
                        try {
                            RuntimeDetect.enterWork(t);
                            t.tick();
                        } catch (Throwable ex) {
                            if (!RuntimeDetect.handleWorkException(ex, d, "blockEntities.tick", t)) throw ex;
                        } finally {
                            if (Threads.ITEM_END) Threads.itemEnd();
                            if (RegionReport.ON) RegionReport.item(d, RegionReport.ITEM_BLOCK_ENTITY, System.nanoTime() - item0, t);
                        }
                    }
                }
            }
        } finally {
            d.tickingBlockEntities = false;
        }
    }
}
