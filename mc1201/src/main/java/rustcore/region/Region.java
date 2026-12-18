package rustcore.region;

import com.mojang.datafixers.util.Either;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraft.world.phys.AABB;
import rustcore.mixin.region.ChunkCacheAccess;

/** Land and entities owned by one region or cell for a phase; single-threaded except under the gate lock. */
public final class Region {
    private static final int SERIAL_TICKS = 200;

    final int id;
    final ServerLevel level;
    private final Regions all;
    private final Gate gate;
    final List<Entity> work = new ArrayList<>();
    /** True for cell waves: all loaded chunks may be read without stopping because blocks and chunks
     * only mutate while all cells are stopped. */
    private final boolean open;
    private boolean quiet;
    final RandomSource random;
    /** Worker thread running this region, or null when observed serially on the server thread. */
    Thread thread;

    Gate.State state = Gate.State.READY;
    int target;
    Entity touchedBy;

    private boolean held;
    private int depth;
    private int counted;
    volatile Entity current;
    private double x, z, reach;

    private final long[] positions = new long[512];
    private final ChunkStatus[] statuses = new ChunkStatus[512];
    private final ChunkAccess[] chunks = new ChunkAccess[512];
    private final boolean[] ticketed = new boolean[512];
    private int cacheOf;
    /** Chunk tickets requested during parallel reads, applied after the phase to match vanilla. */
    final Long2IntOpenHashMap tickets = new Long2IntOpenHashMap();
    private final LongOpenHashSet awayChunks = new LongOpenHashSet();
    private long lastRead = ChunkPos.INVALID_CHUNK_POS;

    final int[] stops = new int[Why.ALL.length];
    final int[] conflicts;
    volatile int ticked;
    int slept;
    long nanos, waited;

    Region(int id, Regions all, Gate gate, Long seed) {
        this.id = id;
        this.all = all;
        this.gate = gate;
        level = all.level;
        conflicts = new int[all.count];
        random = seed == null ? level.random : new SingleThreadedRandomSource(seed);
        open = all.cells != null;
        cacheOf = Phase.chunkChanges;
        Arrays.fill(positions, ChunkPos.INVALID_CHUNK_POS);
    }

    void tickAll(Consumer<Entity> tick) {
        long begin = System.nanoTime();
        try {
            for (Entity entity : work) {
                if (!gate.between(this)) break;
                tickOne(entity, tick);
            }
        } catch (Throwable e) {
            gate.fail(this, e);
        }
        nanos = System.nanoTime() - begin - waited;
    }

    @SuppressWarnings("NonAtomicOperationOnVolatileField")
    void tickOne(Entity entity, Consumer<Entity> tick) {
        current = entity;
        counted = 0;
        lastRead = ChunkPos.INVALID_CHUNK_POS;
        if (entity != null) {
            x = entity.getX();
            z = entity.getZ();
            reach = ((Owned) entity).rustcore$reach();
            if (open) {
                // Re-clamp reach to the root's current position in case another entity moved it since the cut.
                double now;
                try {
                    Entity root = entity.getRootVehicle();
                    now = all.cells.ownerAt(root.getX(), root.getZ()) == id
                            ? all.cells.reach(root.getX(), root.getZ()) - (root == entity ? 0 : Math.hypot(root.getX() - x, root.getZ() - z)) : 0;
                } catch (Throwable thrown) {
                    now = 0;
                }
                reach = Math.max(0, Math.min(reach, now));
            }
        }
        long begin = open ? System.nanoTime() : 0, waitedBefore = waited;
        try {
            tick.accept(entity);
        } finally {
            if (open && entity != null) rustcore.cells.Cells.measured((Owned) entity, System.nanoTime() - begin - (waited - waitedBefore));
            depth = 0;
            // Release any leaked LEAF lock before letting other cells resume.
            if (open && thread instanceof rustcore.free.RegionThread rt) rt.afterCellEntity();
            if (held) {
                held = false;
                if (thread != null) release();
            }
            current = null;
        }
        ticked++;
    }

    public int id() {
        return id;
    }

    public boolean observed() {
        return thread == null;
    }

    public RandomSource random() {
        return random;
    }

    public rustcore.cells.Presence presence() {
        return all.presence;
    }

    public boolean cells() {
        return open;
    }

    public Entity current() {
        return current;
    }

    /** Stops other cells for a player edit without marking the entity serial for future ticks. */
    public void holdPlayer(Why why) {
        quiet = true;
        try {
            hold(why, Gate.ANY);
        } finally {
            quiet = false;
        }
    }

    public boolean ownsBlock(int x, int z) {
        return owner(x + 0.5, z + 0.5) == id;
    }

    public boolean exclusive() {
        return held || depth > 0;
    }

    /** Stops other regions until {@link #leave}; must not be called when already exclusive. */
    public void enter(Why why, int target) {
        stops[why.ordinal()]++;
        if (why.foreign()) away(target);
        acquire(target);
        depth = 1;
    }

    public void leave() {
        if (depth == 0) return;
        depth = 0;
        if (!held) release();
    }

    /** Stops other regions until the current entity finishes ticking. */
    void hold(Why why, int target) {
        if (exclusive()) {
            touch(why, target);
        } else {
            count(why, target);
            if (thread == null) return;
            acquire(target);
        }
        held = true;
    }

    public void touch(Why why, int target) {
        count(why, target);
        gate.touch(this, target);
    }

    public void count(Why why, int target) {
        int bit = 1 << why.ordinal();
        if ((counted & bit) != 0) return;
        counted |= bit;
        stops[why.ordinal()]++;
        if (why.foreign()) away(target);
    }

    private void acquire(int target) {
        gate.stopOthers(this, target);
        // Exclusive now, so this worker may temporarily stand in as the server thread.
        gate.lend(thread);
    }

    private void release() {
        gate.lend(Phase.server);
        gate.letOthersRun(this);
    }

    private void away(int target) {
        if (target >= 0 && target < conflicts.length) conflicts[target]++;
        if (!quiet) keepSerial();
    }

    void keepSerial() {
        Entity entity = current;
        if (entity != null) ((Owned) entity).rustcore$serialUntil(level.getGameTime() + (open ? rustcore.cells.Cells.TOUCHED_TICKS : SERIAL_TICKS));
    }

    private boolean owns(int chunkX, int chunkZ) {
        double dx = (chunkX << 4) + 8 - x, dz = (chunkZ << 4) + 8 - z;
        return dx * dx + dz * dz < reach * reach || all.owner(chunkX, chunkZ) == id;
    }

    int owner(double x, double z) {
        int chunkX = (int) Math.floor(x) >> 4, chunkZ = (int) Math.floor(z) >> 4;
        return owns(chunkX, chunkZ) ? id : all.owner(chunkX, chunkZ);
    }

    /** Returns the region owning an entity search box (including vanilla's 2-block margin), or Gate.ANY. */
    public int owner(AABB box) {
        double dx = Math.max(Math.abs(box.minX - x), Math.abs(box.maxX - x)) + 10, dz = Math.max(Math.abs(box.minZ - z), Math.abs(box.maxZ - z)) + 10;
        if (dx * dx + dz * dz < reach * reach) return id;
        int x0 = (int) Math.floor(box.minX - 2) >> 4, x1 = (int) Math.floor(box.maxX + 2) >> 4, z0 = (int) Math.floor(box.minZ - 2) >> 4, z1 = (int) Math.floor(box.maxZ + 2) >> 4;
        if ((x1 - (long) x0 + 1) * (z1 - (long) z0 + 1) > 4096) return Gate.ANY;
        int found = id;
        for (int cx = x0; cx <= x1; cx++) {
            for (int cz = z0; cz <= z1; cz++) {
                int owner = all.owner(cx, cz);
                if (owner == id || owner == found) continue;
                if (found != id) return Gate.ANY;
                found = owner;
            }
        }
        return found;
    }

    int owner(Entity entity) {
        if (entity == current || !rustcore.Platform.get().isAddedToWorld(entity)) return id;
        if (entity.level() != level) return Gate.ANY;
        Owned owned = (Owned) entity;
        return owned.rustcore$phase() == all.number ? owned.rustcore$region() : owner(entity.getX(), entity.getZ());
    }

    /** Stops other regions if the block entity at pos belongs to another region. */
    public void blockEntity(Level in, BlockPos pos) {
        int owner = in == level ? owner(pos.getX(), pos.getZ()) : Gate.ANY;
        if (owner != id) hold(Why.CHUNK, owner);
    }

    public void reads(ServerChunkCache source, int chunkX, int chunkZ, boolean load) {
        long pos = ChunkPos.asLong(chunkX, chunkZ);
        if (pos == lastRead) return;
        lastRead = pos;
        if (source.level != level) count(Why.CHUNK, Gate.ANY);
        else if (!owns(chunkX, chunkZ)) {
            if (awayChunks.add(pos)) count(Why.CHUNK, all.owner(chunkX, chunkZ));
        } else if (load && !source.hasChunk(chunkX, chunkZ)) count(Why.LOAD, id);
    }

    private int slot(int chunkX, int chunkZ, ChunkStatus status) {
        if (cacheOf != Phase.chunkChanges) {
            cacheOf = Phase.chunkChanges;
            Arrays.fill(positions, ChunkPos.INVALID_CHUNK_POS);
        }
        return chunkX & 15 | (chunkZ & 15) << 4 | (status == ChunkStatus.FULL ? 0 : 256);
    }

    private ChunkAccess store(long pos, int slot, ChunkStatus status, ChunkAccess chunk) {
        if (chunk != null) {
            positions[slot] = pos;
            statuses[slot] = status;
            chunks[slot] = chunk;
            ticketed[slot] = false;
        }
        return chunk;
    }

    private void ticket(long pos, int slot, ChunkStatus status) {
        if (positions[slot] == pos) ticketed[slot] = true;
        int wanted = ChunkLevel.byStatus(status), before = tickets.getOrDefault(pos, Integer.MAX_VALUE);
        if (wanted < before) tickets.put(pos, wanted);
    }

    /** Worker-safe ServerChunkCache.getChunk; reads local/cached chunks lock-free and stops other
     * regions only for foreign chunks or loads. */
    public ChunkAccess chunk(ServerChunkCache source, int chunkX, int chunkZ, ChunkStatus status, boolean load) {
        long pos = ChunkPos.asLong(chunkX, chunkZ);
        boolean here = source.level == level;
        Why why = Why.LOAD;
        int owner = id;
        if (here) {
            int slot = slot(chunkX, chunkZ, status);
            if (positions[slot] == pos && statuses[slot] == status) {
                if (load && !ticketed[slot]) ticket(pos, slot, status);
                return chunks[slot];
            }
            if (open || owns(chunkX, chunkZ)) {
                ChunkHolder holder = ((ChunkCacheAccess) source).rustcore$holder(pos);
                if (holder == null || holder.getTicketLevel() > ChunkLevel.byStatus(status)) {
                    if (!load) return null;
                } else {
                    Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure> either = holder.getFutureIfPresentUnchecked(status).getNow(null);
                    ChunkAccess chunk = either == null ? null : either.left().orElse(null);
                    if (chunk != null) {
                        store(pos, slot, status, chunk);
                        if (load) ticket(pos, slot, status);
                        return chunk;
                    }
                }
            } else {
                why = Why.CHUNK;
                owner = all.owner(chunkX, chunkZ);
            }
        } else {
            why = Why.CHUNK;
            owner = Gate.ANY;
        }
        enter(why, owner);
        try {
            ChunkAccess chunk = source.getChunk(chunkX, chunkZ, status, load);
            // Cache before releasing the stop so concurrent chunk loads cannot invalidate it first.
            return here ? store(pos, slot(chunkX, chunkZ, status), status, chunk) : chunk;
        } finally {
            leave();
        }
    }

    /** Worker-safe ServerChunkCache.getChunkNow (vanilla returns null off the server thread). */
    public LevelChunk chunkNow(ServerChunkCache source, int chunkX, int chunkZ) {
        long pos = ChunkPos.asLong(chunkX, chunkZ);
        boolean here = source.level == level;
        int slot = here ? slot(chunkX, chunkZ, ChunkStatus.FULL) : 0;
        ChunkAccess chunk;
        if (here && positions[slot] == pos) {
            chunk = chunks[slot];
        } else if (here && (open || owns(chunkX, chunkZ))) {
            ChunkHolder holder = ((ChunkCacheAccess) source).rustcore$holder(pos);
            if (holder == null) return null;
            Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure> either = holder.getFutureIfPresent(ChunkStatus.FULL).getNow(null);
            chunk = store(pos, slot, ChunkStatus.FULL, either == null ? null : either.left().orElse(null));
        } else {
            enter(Why.CHUNK, here ? all.owner(chunkX, chunkZ) : Gate.ANY);
            try {
                chunk = source.getChunkNow(chunkX, chunkZ);
                if (here) store(pos, slot(chunkX, chunkZ, ChunkStatus.FULL), ChunkStatus.FULL, chunk);
            } finally {
                leave();
            }
        }
        return chunk instanceof LevelChunk full ? full : null;
    }
}
