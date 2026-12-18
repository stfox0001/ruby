package rustcore.free;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import rustcore.mixin.free.ChunkMapAccess;
import rustcore.mixin.free.FreeLevelAccess;
import rustcore.mixin.free.FreeServerLevelAccess;
import rustcore.mixin.free.LateAccess;
import rustcore.mixin.free.TorchTogglesAccess;

/** Installs free regions into an already-running ServerLevel on the Server thread between ticks.
 * The constructor snapshots level state read-only; apply() swaps fields and moves state into VOID. */
final class LateStart {
    final ServerLevel level;
    final FreeLevel fl;
    private final LevelTicks<Block> oldBlocks;
    private final LevelTicks<Fluid> oldFluids;
    private final List<Map.Entry<Long, LevelChunkTicks<Block>>> blockContainers = new ArrayList<>();
    private final List<Map.Entry<Long, LevelChunkTicks<Fluid>>> fluidContainers = new ArrayList<>();
    private final List<Entity> entities = new ArrayList<>();
    private final List<TickingBlockEntity> tickers;
    private final List<BlockEntity> fresh;
    private final List<BlockEventData> events;
    private final List<RedstoneTorchBlock.Toggle> toggles;
    private final List<LevelChunk> chunks = new ArrayList<>();
    int scheduled;

    LateStart(ServerLevel level) {
        this.level = level;
        FreeServerLevelAccess sl = (FreeServerLevelAccess) level;
        FreeLevelAccess la = (FreeLevelAccess) level;
        oldBlocks = level.getBlockTicks();
        oldFluids = level.getFluidTicks();
        if (oldBlocks instanceof RegionTicks || oldFluids instanceof RegionTicks) throw new IllegalStateException("the level has region ticks already");
        for (Long2ObjectMap.Entry<LevelChunkTicks<Block>> e : RegionTicks.containers(oldBlocks).long2ObjectEntrySet()) {
            blockContainers.add(Map.entry(e.getLongKey(), e.getValue()));
            scheduled += e.getValue().count();
        }
        for (Long2ObjectMap.Entry<LevelChunkTicks<Fluid>> e : RegionTicks.containers(oldFluids).long2ObjectEntrySet()) {
            fluidContainers.add(Map.entry(e.getLongKey(), e.getValue()));
            scheduled += e.getValue().count();
        }
        sl.rustcore$tickList().forEach(entities::add);
        tickers = new ArrayList<>(la.rustcore$tickers());
        tickers.addAll(la.rustcore$pendingTickers());
        fresh = level instanceof FreshLists f ? f.rustcore$fresh() : List.of();
        events = new ArrayList<>(sl.rustcore$blockEvents());
        List<RedstoneTorchBlock.Toggle> t = TorchTogglesAccess.rustcore$recent().get(level);
        toggles = t == null ? List.of() : new ArrayList<>(t);
        ChunkMapAccess map = (ChunkMapAccess) level.getChunkSource().chunkMap;
        LongOpenHashSet seen = new LongOpenHashSet();
        List<ChunkHolder> holders = new ArrayList<>();
        map.rustcore$visibleMap().values().forEach(holders::add);
        holders.addAll(map.rustcore$updating().values());
        holders.addAll(map.rustcore$pendingUnloads().values());
        for (ChunkHolder h : holders) {
            ChunkAccess c = h.getLatestChunk();
            if (c instanceof ImposterProtoChunk p) c = p.getWrapped();
            if (c instanceof LevelChunk lc && ((LateAccess) lc).rustcore$loaded() && seen.add(lc.getPos().toLong())) chunks.add(lc);
        }
        // Create Global last so Global.activate can roll back if a later level fails.
        fl = ((FreeHolder) level).rustcore$newFree();
    }

    /** Swaps level fields and migrates state on the Server thread; throws here leave the level partially mutated. */
    void apply() {
        FreeServerLevelAccess sl = (FreeServerLevelAccess) level;
        FreeLevelAccess la = (FreeLevelAccess) level;
        ((FreeHolder) level).rustcore$install(fl);
        for (Map.Entry<Long, LevelChunkTicks<Block>> e : blockContainers) {
            ChunkPos pos = new ChunkPos(e.getKey());
            oldBlocks.removeContainer(pos);
            fl.blockTicks.addContainer(pos, e.getValue());
        }
        for (Map.Entry<Long, LevelChunkTicks<Fluid>> e : fluidContainers) {
            ChunkPos pos = new ChunkPos(e.getKey());
            oldFluids.removeContainer(pos);
            fl.fluidTicks.addContainer(pos, e.getValue());
        }
        ((RetiredTicks) oldBlocks).rustcore$retireTo(fl.blockTicks);
        ((RetiredTicks) oldFluids).rustcore$retireTo(fl.fluidTicks);
        for (Entity e : entities) fl.tickList.add(e);
        la.rustcore$tickers().clear();
        la.rustcore$pendingTickers().clear();
        for (TickingBlockEntity t : tickers) {
            if (FreeLevel.posOf(t) == null) {
                // Positionless ticker stays in VOID.
                fl.VOID.tickers.add(t);
            } else {
                fl.addTicker(t);
            }
        }
        if (level instanceof FreshLists f) {
            f.rustcore$clearFresh();
            if (!fresh.isEmpty()) fl.addFresh(fresh);
        }
        sl.rustcore$blockEvents().clear();
        for (BlockEventData e : events) fl.blockEvent(e);
        // Lockstep keeps redstone torch history on the server level.
        if (!fl.synchronizedTicks() && !toggles.isEmpty()) {
            TorchTogglesAccess.rustcore$recent().remove(level);
            fl.VOID.toggles.addAll(toggles);
        }
        if (Global.THREADS) fl.installSafeMaps();
        Optimod.levelMade(level);
        for (LevelChunk c : chunks) fl.chunkLoaded(c);
    }

    String counts() {
        return String.format(java.util.Locale.ROOT, "%s: %d chunks, %d tick containers (%d scheduled ticks), %d entities, %d tickers, %d fresh, %d block events, %d torch toggles",
            level.dimension().identifier(), chunks.size(), blockContainers.size() + fluidContainers.size(), scheduled, entities.size(), tickers.size(), fresh.size(), events.size(), toggles.size());
    }
}
