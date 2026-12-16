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

/** The land and the entities of one group of players for one phase. Used by one thread only, except where the gate is locked. */
public final class Region {
    /** An entity which touched another region stays with the server thread for this many ticks. */
    private static final int SERIAL_TICKS = 200;

    final int id;
    final ServerLevel level;
    private final Regions all;
    private final Gate gate;
    final List<Entity> work = new ArrayList<>();
    /**
     * Cells: every loaded chunk of the level may be read without a stop. Blocks change only while all cells stand still (every block
     * change stops the others), and chunks come and go only then too. Between regions with their own clocks this would not hold.
     */
    private final boolean open;
    /** Set while a player is changed in cells: that stops the others but does not keep the entity on the region's own thread. */
    private boolean quiet;
    final RandomSource random;
    /** Null while the server thread ticks this region. Then nothing is stopped, only counted. A pool thread of the free regions for FreeCells. */
    Thread thread;

    // For the gate.
    Gate.State state = Gate.State.READY;
    int target;
    /** The last foreign entity which touched this region while it was in the middle of an entity of its own. */
    Entity touchedBy;

    /** Others stand still until the end of this entity's tick, or until the call that asked for it ends. */
    private boolean held;
    private int depth;
    /** The reasons already counted for this entity, except those of enter. */
    private int counted;
    volatile Entity current;
    private double x, z, reach;

    // Chunks of the finished status in the first half, all others in the second.
    private final long[] positions = new long[512];
    private final ChunkStatus[] statuses = new ChunkStatus[512];
    private final ChunkAccess[] chunks = new ChunkAccess[512];
    private final boolean[] ticketed = new boolean[512];
    private int cacheOf;
    /** The original keeps every chunk somebody asked for loaded for a tick. Added when the regions are done. */
    final Long2IntOpenHashMap tickets = new Long2IntOpenHashMap();
    private final LongOpenHashSet awayChunks = new LongOpenHashSet();
    private long lastRead = ChunkPos.INVALID_CHUNK_POS;

    final int[] stops = new int[Why.ALL.length];
    /** Stops which touched another region, by its number. */
    final int[] conflicts;
    volatile int ticked;
    int slept;
    long nanos, waited;

    /** Without a seed it draws from the level, as shadow mode must. */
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

    /** On a worker. */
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
                // C4: another entity may have moved this one since the wave was cut. The reach stored then holds only around the old spot:
                // take at most what the cut leaves at the root's position of now, and nothing off this cell's land.
                double now;
                try {
                    Entity root = entity.getRootVehicle();
                    now = all.cells.ownerAt(root.getX(), root.getZ()) == id
                            ? all.cells.reach(root.getX(), root.getZ()) - (root == entity ? 0 : Math.hypot(root.getX() - x, root.getZ() - z)) : 0;
                } catch (Throwable thrown) {
                    // A mod override of getRootVehicle that throws (M9): the most careful stops; the tick itself meets its guard.
                    now = 0;
                }
                reach = Math.max(0, Math.min(reach, now));
            }
        }
        long begin = open ? System.nanoTime() : 0, waitedBefore = waited;
        try {
            tick.accept(entity);
        } finally {
            // Cells: the work of this entity for the next cut, without the time it waited for the others.
            if (open && entity != null) rustcore.cells.Cells.measured((Owned) entity, System.nanoTime() - begin - (waited - waitedBefore));
            depth = 0;
            // C3: a LEAF lock left by an exception in this entity is given back before the others may run again.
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

    /** True when only the server thread is at work, so hooks may count but not step in. */
    public boolean observed() {
        return thread == null;
    }

    /** The numbers this cell draws from (Level.random of the free regions stands in for it while a cell runs). */
    public RandomSource random() {
        return random;
    }

    /** Free regions: where the entities of the region stood when the wave began; null in the barrier prototype. */
    public rustcore.cells.Presence presence() {
        return all.presence;
    }

    /** True when this region is a cell of rustcore.cells. */
    public boolean cells() {
        return open;
    }

    /** The current entity of this thread, or null. */
    public Entity current() {
        return current;
    }

    /** Cells: a player belongs to no cell, so changing one stops the others; but players are touched often and stay ticked first. */
    public void holdPlayer(Why why) {
        quiet = true;
        try {
            hold(why, Gate.ANY);
        } finally {
            quiet = false;
        }
    }

    /** Cells: whether this cell may change entity sections at this block without a stop. */
    public boolean ownsBlock(int x, int z) {
        return owner(x + 0.5, z + 0.5) == id;
    }

    public boolean exclusive() {
        return held || depth > 0;
    }

    /** Stops the others until {@link #leave}. Only when it has not stopped them already. */
    public void enter(Why why, int target) {
        stops[why.ordinal()]++;
        if (why.foreign()) away(target);
        acquire(target);
        depth = 1;
    }

    /** Every enter is the outer one: inside, the hooks see that the others stand still and do nothing. */
    public void leave() {
        if (depth == 0) return;
        depth = 0;
        if (!held) release();
    }

    /** Stops the others until this entity has been ticked. */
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

    /** Has the stop already, maybe for a matter of its own. That one did not wait for the region which is touched now. */
    public void touch(Why why, int target) {
        count(why, target);
        gate.touch(this, target);
    }

    /** Once for each reason and entity. In shadow and split the real number may be higher for a reason that repeats in one tick. */
    public void count(Why why, int target) {
        int bit = 1 << why.ordinal();
        if ((counted & bit) != 0) return;
        counted |= bit;
        stops[why.ordinal()]++;
        if (why.foreign()) away(target);
    }

    private void acquire(int target) {
        gate.stopOthers(this, target);
        // Now this thread is the only one that does anything, so it may also be the server thread for those who ask.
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

    /** Whose land a search for entities touches. It also looks 2 blocks around the box. */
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

    /** The region an entity belongs to. One that is not in the world yet belongs to its creator. */
    int owner(Entity entity) {
        if (entity == current || !rustcore.Platform.get().isAddedToWorld(entity)) return id;
        if (entity.level() != level) return Gate.ANY;
        Owned owned = (Owned) entity;
        return owned.rustcore$phase() == all.number ? owned.rustcore$region() : owner(entity.getX(), entity.getZ());
    }

    /** Before a block entity is given out: stops the others when it stands in another region. */
    public void blockEntity(Level in, BlockPos pos) {
        int owner = in == level ? owner(pos.getX(), pos.getZ()) : Gate.ANY;
        if (owner != id) hold(Why.CHUNK, owner);
    }

    /** In shadow and split: would a worker have to stop the others for this chunk? */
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

    /**
     * ServerChunkCache.getChunk for a worker which has not stopped the others. Only reads what stands still in the phase, and never
     * waits for the server thread. Blocks change only while all stand still, so a foreign chunk may be read again once it is here.
     */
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
            // Remembered before the others go on, since they may load chunks and make it old.
            return here ? store(pos, slot(chunkX, chunkZ, status), status, chunk) : chunk;
        } finally {
            leave();
        }
    }

    /** ServerChunkCache.getChunkNow for a worker, which gets null from the original. */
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
