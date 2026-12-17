package rustcore.free;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;
import rustcore.mixin.free.ChunkCacheAccess;
import rustcore.mixin.free.ChunkMapAccess;
import rustcore.region.Hooks;

/**
 * Audits of mode turn, every {@link Free#AUDIT} ticks after the phase, and a statistics line every
 * {@link Free#REPORT} ticks. Each rule names what must hold; a broken one is logged with "[free] AUDIT" and counted.
 */
final class FreeCheck {
    private static final Logger LOG = LogUtils.getLogger();

    private final FreeLevel fl;
    long audits, errors, misplaced, missed, stuck;
    private long lastDoubles, lastRemounts;
    private boolean hooksChecked;
    private final List<String> late = new ArrayList<>();
    private long reportAt = System.nanoTime();

    FreeCheck(FreeLevel fl) {
        this.fl = fl;
    }

    /** Something found outside an audit; reported with the next one. */
    void problem(String what) {
        late.add(what);
    }

    void afterPhase(boolean entities) {
        if (Free.AUDIT > 0 && fl.stamp % Free.AUDIT == 0) audit(entities);
        if (Free.REPORT > 0 && fl.stamp % Free.REPORT == 0) report();
    }

    /** A window held by the STOP with regions stopped mid-tick: the report only, no audit (see FreeLevel.windowEnd). */
    void reportOnly() {
        if (Free.REPORT > 0 && fl.stamp % Free.REPORT == 0) report();
    }

    private void audit(boolean entitiesRan) {
        // fix: tick writes posted by other threads go into the maps first (all regions are held here), so the audit sees them.
        if (!fl.synchronizedTicks()) RegionTicks.drainAll(fl);
        List<String> bad = new ArrayList<>(late);
        late.clear();
        audits++;
        if (!hooksChecked) {
            hooksChecked = true;
            for (String m : Hooks.missingFree()) bad.add("hook: " + m);
        }
        String l = fl.land.audit();
        if (l != null) bad.add("land: " + l);
        // The section map is the land.
        Long2ObjectMap<RegionData> owners = fl.owners();
        int sections = 0;
        for (Region r : fl.land.regions()) {
            if (!(r.game instanceof RegionData d) || d.region != r) {
                bad.add(r + " has no data of its own");
                continue;
            }
            for (long s : r.sections()) {
                sections++;
                if (owners.get(s) != d) bad.add("section map: " + Land.sx(s) + "," + Land.sz(s) + " -> " + owners.get(s) + " but land says " + r);
            }
        }
        if (sections != owners.size()) bad.add("section map has " + owners.size() + " sections, land " + sections);
        // Land exists exactly where chunks are loaded.
        for (Long2ObjectMap.Entry<LongArrayList> e : fl.chunks.long2ObjectEntrySet()) {
            if (e.getValue().isEmpty()) bad.add("empty chunk list kept");
            if (!fl.land.hasLand(e.getLongKey())) bad.add("loaded chunks without land at section " + Land.sx(e.getLongKey()) + "," + Land.sz(e.getLongKey()));
        }
        if (fl.chunks.size() != sections) bad.add(fl.chunks.size() + " sections with loaded chunks, " + sections + " with land");
        List<RegionData> all = fl.all();
        // Clocks of mode turn: every region that ticked shows the game time and runs its ticks on it.
        long game = fl.level.getGameTime();
        int count = fl.server.getTickCount();
        for (RegionData d : all) {
            if (d == fl.VOID || d.phase != fl.stamp) continue;
            Clock.Own o = d.region.clock();
            if (o.shown() != game || o.tickTime() != game || o.count() != count) bad.add(d + " clock shown " + o.shown() + " tick " + o.tickTime() + " count " + o.count() + " but game " + game + " count " + count);
        }
        // Entities: each listed entity in one list, with the field naming it; count kept.
        Map<Entity, RegionData> seen = new IdentityHashMap<>();
        int listed = 0, wrongPlace = 0, notTicked = 0;
        DistanceManager dm = ((ChunkCacheAccess) fl.level.getChunkSource()).rustcore$distanceManager();
        for (RegionData d : all) {
            for (Entity e : d.ents.values()) {
                listed++;
                if (seen.put(e, d) != null) bad.add("entity " + e + " in two lists");
                if (((FreeEntity) e).rustcore$zone() != d) bad.add("entity " + e + " in " + d + " but its field says " + ((FreeEntity) e).rustcore$zone());
                if (e.level() != fl.level) bad.add("entity " + e + " of another level in " + d);
                if (fl.zoneOf(e) != d) wrongPlace++;
                else if (entitiesRan && d != fl.VOID && d.phase == fl.stamp && ((FreeEntity) e).rustcore$looped() != fl.stamp && e.tickCount > 0 && !e.isRemoved() && !rustcore.Platform.get().isPartEntity(e)
                    && dm.inEntityTickingRange(e.chunkPosition().toLong()) && (e.getVehicle() == null || e.getVehicle().isRemoved() || !e.getVehicle().hasPassenger(e))) notTicked++;
            }
        }
        if (listed != fl.listed.get()) bad.add("lists hold " + listed + " entities, count says " + fl.listed.get());
        misplaced += wrongPlace;
        missed += notTicked;
        // Only an entity that moved into a region which had already ticked may miss a tick.
        if (notTicked > fl.transfersThisPhase) bad.add(notTicked + " entities in ticking range were not ticked, only " + fl.transfersThisPhase + " moved between regions");
        long doubles = fl.doubles.sum();
        if (doubles != lastDoubles) bad.add((doubles - lastDoubles) + " entities ticked twice in one server tick, last " + fl.lastDouble);
        lastDoubles = doubles;
        long remounts = fl.remounts.sum();
        if (remounts != lastRemounts && LOG.isDebugEnabled()) LOG.debug("[free] {}: {} entities ticked twice in one tick with a mount or dismount between, as the original does", fl.level.dimension().location(), remounts - lastRemounts);
        lastRemounts = remounts;
        // Block entity tickers and block events in their owner's lists, once.
        Set<TickingBlockEntity> tickers = Collections.newSetFromMap(new IdentityHashMap<>());
        for (RegionData d : all) {
            for (List<TickingBlockEntity> list : List.of(d.tickers, d.pendingTickers)) {
                for (TickingBlockEntity t : list) {
                    BlockPos at = FreeLevel.posOf(t);
                    if (!tickers.add(t)) bad.add("ticker at " + at + " twice");
                    if (!t.isRemoved() && fl.zoneAt(at) != d) bad.add("ticker at " + at + " in " + d + ", owner " + fl.zoneAt(at));
                }
            }
            for (BlockEventData e : d.events) if (fl.zoneAt(e.pos()) != d) bad.add("block event at " + e.pos() + " in " + d);
        }
        // Lockstep has one level queue with vanilla save times. Other modes use per-owner clocks.
        boolean shared = fl.synchronizedTicks();
        for (boolean blocks : new boolean[] {true, false}) {
            int containers = 0;
            RegionTicks<?> queue = blocks ? fl.blockTicks : fl.fluidTicks;
            for (RegionData d : all) {
                LevelTicks<?> t = queue.of(d);
                if (shared) {
                    if (!RegionTicks.containers(t).isEmpty()) bad.add("private tick containers in lockstep in " + d);
                    if (d != fl.VOID) continue;
                    t = queue; // Audit the level index once, before the live owners.
                }
                for (Long2ObjectMap.Entry<? extends LevelChunkTicks<?>> e : RegionTicks.containers(t).long2ObjectEntrySet()) {
                    containers++;
                    long pos = e.getLongKey();
                    if (!shared && fl.zoneOfChunk(ChunkPos.getX(pos), ChunkPos.getZ(pos)) != d) bad.add((blocks ? "block" : "fluid") + " ticks of chunk " + new ChunkPos(pos) + " in " + d);
                    if (!fl.loaded(pos)) bad.add((blocks ? "block" : "fluid") + " ticks of unloaded chunk " + new ChunkPos(pos));
                    if (((FreeTicks) e.getValue()).rustcore$level() != (shared ? null : fl)) bad.add("wrong tick clock for chunk " + new ChunkPos(pos));
                    ScheduledTick<?> head = e.getValue().peek();
                    if (d != fl.VOID && d.phase == fl.stamp && head != null && head.triggerTick() < d.region.clock().tickTime() && fl.tickCheck.test(pos)) {
                        stuck++;
                        bad.add((blocks ? "block" : "fluid") + " tick at " + head.pos() + " due " + head.triggerTick() + " still waits at " + d.region.clock().tickTime());
                    }
                }
            }
            int loaded = 0;
            for (LongArrayList c : fl.chunks.values()) loaded += c.size();
            if (containers != loaded) bad.add(containers + " " + (blocks ? "block" : "fluid") + " tick containers for " + loaded + " loaded chunks");
        }
        // Every ticking chunk lies on land, so some region ticks it.
        for (ChunkHolder h : ((ChunkMapAccess) fl.level.getChunkSource().chunkMap).rustcore$chunks()) {
            if (h.getTickingChunk() != null && !fl.loaded(h.getPos().toLong())) bad.add("ticking chunk " + h.getPos() + " without land");
        }
        if (bad.isEmpty()) return;
        errors += bad.size();
        LOG.error("[free] AUDIT {} tick {}: {} problems", fl.level.dimension().location(), fl.stamp, bad.size());
        for (int i = 0; i < Math.min(20, bad.size()); i++) LOG.error("[free] AUDIT   {}", bad.get(i));
    }

    private void report() {
        long now = System.nanoTime();
        double secs = (now - reportAt) / 1e9;
        reportAt = now;
        List<RegionData> all = fl.all();
        StringBuilder b = new StringBuilder();
        b.append("[free] ").append(fl.level.dimension().location()).append(" tick ").append(fl.stamp).append(": regions ").append(all.size() - 1)
            .append(", chunks loaded ").append(fl.chunkLoads).append(" unloaded ").append(fl.chunkUnloads).append(" setLoaded(false) ").append(fl.falseLoads).append(", land ops ").append(fl.landOps).append(" (deferred ").append(fl.deferredOps).append("), merges ").append(fl.land.merges)
            .append(", splits ").append(fl.land.splits).append(", transfers ").append(fl.transfers).append(", converted ticks ")
            .append(fl.blockTicks.converted + fl.fluidTicks.converted).append(String.format(", phase %.2f ms/tick", fl.phases == 0 ? 0 : fl.phaseNanos / 1e6 / fl.phases))
            .append(", audits ").append(audits).append(" errors ").append(errors).append(", misplaced ").append(misplaced).append(" missed ").append(missed)
            .append(", VOID entities ").append(fl.VOID.ents.size());
        fl.phases = 0;
        fl.phaseNanos = 0;
        for (RegionData d : all) {
            if (d == fl.VOID) continue;
            // d.ticks/d.nanos may still be written by a region thread after its last unit (RegionTick.run, same lock).
            synchronized (d) {
                b.append(String.format("%n[free]   %s: sections %d, chunks %d, entities %d, tickers %d, ticked %d/s, %.2f ms/tick, moved %d+%d", d, d.region.sections().size(),
                    d.lastChunks, d.ents.size(), d.tickers.size(), (int) Math.round(d.entities / secs), d.ticks == 0 ? 0 : d.nanos / 1e6 / d.ticks, d.transfersBefore, d.transfersAfter));
                d.nanos = 0;
                d.ticks = 0;
                d.entities = 0;
                d.chunks = 0;
            }
        }
        LOG.info(b.toString());
    }
}
