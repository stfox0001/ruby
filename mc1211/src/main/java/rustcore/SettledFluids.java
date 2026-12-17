package rustcore;

import it.unimi.dsi.fastutil.shorts.ShortList;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.FluidState;
import rustcore.mixin.ChunkCacheLastAccess;
import sun.misc.Unsafe;

/**
 * When a generated chunk starts ticking, the game ticks every marked water and lava block once. Almost all of those
 * ticks change nothing. This finds them, so that only the others have to run.
 */
public final class SettledFluids {
    private static final int BUFFER = 4 << 20;
    private static final int HEADER = 16;
    private static final int SLOT = 16;
    /** One chunk in this many is checked against live blocks in rust mode. */
    private static final int VERIFY_EVERY = 32;
    static final Unsafe UNSAFE = unsafe();

    private static Mode mode = Mode.OFF;
    private static boolean tagsOk;
    private static Thread serverThread;
    private static long buffer;
    private static int nativeErrors;

    /** Raised by every block write and, in shadow mode, by every other world operation of the server thread. */
    private static long changes;

    private static long chunks, positions, skipped, rechecked, original, missed, mismatches, scans, nanos, scanNanos;
    private static long lastReport = System.nanoTime(), reportedChunks;
    /** Shadow mode: the scan and the live tests next to the original may use only a share of the time. */
    private static final ShadowBudget BUDGET = new ShadowBudget("chunks");

    private SettledFluids() {}

    /** The answer for one chunk. Plain heap data, so nested chunks and exceptions cannot damage it. */
    public static final class Scan {
        final long start = System.nanoTime();
        boolean allowed;
        boolean verify;
        /** Shadow mode: this chunk is compared (ShadowBudget); otherwise only the original ticks run. */
        boolean shadowed;
        long changesAtScan;
        long[] settled;
        int minY;
    }

    static void start(Thread thread) {
        serverThread = thread;
        mode = Mode.feature("fluid");
        if (mode == Mode.OFF) return;
        Set<String> unknown = Gates.unknownMixins();
        if (!unknown.isEmpty()) {
            unknown.forEach(m -> RustCore.LOG.warn("[ruby] unknown change to the fluid rules: {}", m));
            if (mode != Mode.SHADOW) {
                disable("a mod changes the fluid rules");
                return;
            }
        }
        if (mode == Mode.RUST || mode == Mode.SHADOW) {
            String problem = UNSAFE == null ? "no Unsafe" : NativeLib.load();
            if (problem == null) {
                // Once per process: a client starts a new server for every world it opens.
                if (buffer == 0) buffer = UNSAFE.allocateMemory(BUFFER);
            } else {
                RustCore.LOG.warn("[ruby] Rust library not usable, using Java: {}", problem);
                if (mode == Mode.RUST) mode = Mode.JAVA;
            }
        }
        tagsChanged();
        RustCore.LOG.info("[ruby] mode {} (asked for {}), Rust library {}", mode, Mode.CURRENT, buffer != 0);
    }

    static void tagsChanged() {
        StateFlags.clear();
        tagsOk = Gates.tagsAllow();
    }

    private static void disable(String reason) {
        RustCore.LOG.warn("[ruby] switched off, the original code runs: {}", reason);
        mode = Mode.OFF;
    }

    /** Called from mixins for anything that changes the world. */
    public static void changed() {
        if (Thread.currentThread() == serverThread) changes++;
    }

    public static Scan begin(LevelChunk chunk) {
        Scan scan = new Scan();
        if (Thread.currentThread() != serverThread || mode == Mode.OFF || !(chunk.getLevel() instanceof ServerLevel level)) return scan;
        // The debug flags change which faces admit spread, including across the half-world boundary.
        if (net.minecraft.SharedConstants.DEBUG_DISABLE_LIQUID_SPREADING || net.minecraft.SharedConstants.DEBUG_ONLY_GENERATE_HALF_THE_WORLD) return scan;
        scan.allowed = tagsOk && !level.isDebug() && Gates.nobodyListens();
        if (mode == Mode.SHADOW && !(scan.shadowed = BUDGET.allow())) return scan;
        if (buffer != 0 && mode != Mode.JAVA && (scan.allowed || mode == Mode.SHADOW)) {
            long t = System.nanoTime();
            scan.changesAtScan = changes;
            scan.minY = level.getMinY();
            scan.settled = scan(level, chunk);
            scan.verify = scans++ % VERIFY_EVERY == 0;
            scanNanos += System.nanoTime() - t;
        }
        return scan;
    }

    public static void end(Scan scan) {
        if (Thread.currentThread() != serverThread) return;
        chunks++;
        nanos += System.nanoTime() - scan.start;
        if (scan.shadowed) BUDGET.spent(scan.start);
    }

    /** Replaces the FluidState.tick call of LevelChunk.postProcessGeneration. */
    public static void tick(Scan scan, FluidState state, ServerLevel level, BlockPos pos, BlockState block) {
        if (Thread.currentThread() != serverThread) {
            state.tick(level, pos, block);
            return;
        }
        positions++;
        if (mode == Mode.SHADOW && (scan == null || scan.shadowed)) {
            shadow(scan, state, level, pos, block);
        } else if (mode == Mode.SHADOW) {
            original++;
            state.tick(level, pos, block);
        } else if (mode != Mode.OFF && scan != null && scan.allowed && isSettled(scan, level, pos)) {
            skipped++;
        } else {
            original++;
            state.tick(level, pos, block);
        }
    }

    private static boolean isSettled(Scan scan, Level level, BlockPos pos) {
        if (scan.settled == null) return live(level, pos);
        // A write since the scan may have changed a neighbour.
        if (scan.changesAtScan != changes) {
            rechecked++;
            return live(level, pos);
        }
        boolean answer = bit(scan, pos);
        if (answer && scan.verify && !live(level, pos)) {
            mismatch("Rust and live blocks disagree", level, pos);
            disable("wrong answer from Rust");
            return false;
        }
        return answer;
    }

    private static void shadow(Scan scan, FluidState state, ServerLevel level, BlockPos pos, BlockState block) {
        boolean live = live(level, pos);
        if (scan != null && scan.settled != null) {
            if (scan.changesAtScan != changes) rechecked++;
            else if (bit(scan, pos) && !live) mismatch("Rust says settled, Java does not", level, pos);
            else if (bit(scan, pos) != live) rustUnknown++;
        }
        long before = changes;
        state.tick(level, pos, block);
        if (live) {
            skipped++;
            if (changes != before) mismatch("a settled tick changed the world", level, pos);
        } else {
            original++;
            if (changes == before) missed++;
        }
    }

    /** Positions only Java could settle, because Rust was not given one of the sections. */
    private static long rustUnknown;

    private static void mismatch(String what, Level level, BlockPos pos) {
        if (mismatches++ < 20) {
            RustCore.LOG.error("[ruby] MISMATCH {} at {} in {}: {} below {} sides {} {} {} {}", what, pos, level.dimension().identifier(),
                peek(level, pos), peek(level, pos.below()), peek(level, pos.west()),
                peek(level, pos.east()), peek(level, pos.north()), peek(level, pos.south()));
        }
    }

    /** The settled test on the blocks as they are now. See settled.rs for the same rules. */
    private static boolean live(Level level, BlockPos pos) {
        int own = flags(level, pos);
        int below;
        int side;
        if ((own & StateFlags.WATER_SOURCE) != 0) {
            below = (own & StateFlags.OPEN_WATER) | StateFlags.NO_HOLD;
            side = StateFlags.WATER | StateFlags.NO_HOLD;
        } else if ((own & StateFlags.LAVA_SOURCE) != 0) {
            below = StateFlags.LAVA | StateFlags.NO_HOLD;
            side = StateFlags.LAVA | StateFlags.WATER | StateFlags.NO_HOLD;
        } else {
            return false;
        }
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        if (y <= level.getMinY()) return false;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        return (flags(level, p.set(x, y - 1, z)) & below) != 0
            && (flags(level, p.set(x - 1, y, z)) & side) != 0
            && (flags(level, p.set(x + 1, y, z)) & side) != 0
            && (flags(level, p.set(x, y, z - 1)) & side) != 0
            && (flags(level, p.set(x, y, z + 1)) & side) != 0;
    }

    private static int flags(Level level, BlockPos pos) {
        BlockState state = peek(level, pos);
        return state == null ? 0 : StateFlags.of(state);
    }

    private static final long[] PEEK_POS = new long[4];
    private static final ChunkStatus[] PEEK_STATUS = new ChunkStatus[4];
    private static final ChunkAccess[] PEEK_CHUNK = new ChunkAccess[4];

    /**
     * The block at pos (inside the build height) if its chunk is loaded, else null. Level.getBlockState would go through
     * getChunk, which reorders the chunk cache's 4 last lookups and adds an UNKNOWN ticket on a miss, before the original
     * tick and in another order than it. getChunkNow adds no ticket, and the cache is put back as it was (as in scan).
     */
    private static BlockState peek(Level level, BlockPos pos) {
        if (!(level instanceof ServerLevel server)) return null;
        ChunkCacheLastAccess last = (ChunkCacheLastAccess) server.getChunkSource();
        long[] lastPos = last.rustcore$lastChunkPos();
        ChunkStatus[] lastStatus = last.rustcore$lastChunkStatus();
        ChunkAccess[] lastChunk = last.rustcore$lastChunk();
        if (lastPos.length != PEEK_POS.length || lastStatus.length != PEEK_STATUS.length || lastChunk.length != PEEK_CHUNK.length) return null;
        System.arraycopy(lastPos, 0, PEEK_POS, 0, PEEK_POS.length);
        System.arraycopy(lastStatus, 0, PEEK_STATUS, 0, PEEK_STATUS.length);
        System.arraycopy(lastChunk, 0, PEEK_CHUNK, 0, PEEK_CHUNK.length);
        try {
            LevelChunk chunk = server.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            return chunk == null ? null : chunk.getBlockState(pos);
        } finally {
            System.arraycopy(PEEK_POS, 0, lastPos, 0, PEEK_POS.length);
            System.arraycopy(PEEK_STATUS, 0, lastStatus, 0, PEEK_STATUS.length);
            System.arraycopy(PEEK_CHUNK, 0, lastChunk, 0, PEEK_CHUNK.length);
            Arrays.fill(PEEK_CHUNK, null);
        }
    }

    private static boolean bit(Scan scan, BlockPos pos) {
        int i = index(pos.getX() & 15, pos.getY() - scan.minY, pos.getZ() & 15);
        return (scan.settled[i >> 6] >>> i & 1) != 0;
    }

    private static int index(int x, int y, int z) {
        return y << 8 | z << 4 | x;
    }

    /** One bit per block of the chunk, or null if the live test has to be used. */
    private static long[] scan(ServerLevel level, LevelChunk chunk) {
        ShortList[] marked = chunk.getPostProcessing();
        int sections = chunk.getSectionsCount();
        if (marked.length != sections || nativeErrors >= 3) return null;
        int count = 0;
        boolean[] needed = new boolean[sections + 1];
        for (int s = 0; s < sections; s++) {
            if (marked[s] == null || marked[s].isEmpty()) continue;
            count += marked[s].size();
            needed[s] = true;
        }
        if (count == 0) return null;
        int cx = chunk.getPos().x;
        int cz = chunk.getPos().z;
        // getChunkNow stores what it finds in the chunk cache's 4 last lookups, which decide whether a later getChunk adds
        // an UNKNOWN ticket. The original never looks these up here, so the cache is put back as it was.
        ChunkCacheLastAccess last = (ChunkCacheLastAccess) level.getChunkSource();
        long[] lastPos = last.rustcore$lastChunkPos().clone();
        ChunkStatus[] lastStatus = last.rustcore$lastChunkStatus().clone();
        ChunkAccess[] lastChunk = last.rustcore$lastChunk().clone();
        LevelChunk[] around;
        try {
            around = new LevelChunk[] {
                chunk, level.getChunkSource().getChunkNow(cx - 1, cz), level.getChunkSource().getChunkNow(cx + 1, cz),
                level.getChunkSource().getChunkNow(cx, cz - 1), level.getChunkSource().getChunkNow(cx, cz + 1),
            };
        } finally {
            System.arraycopy(lastPos, 0, last.rustcore$lastChunkPos(), 0, lastPos.length);
            System.arraycopy(lastStatus, 0, last.rustcore$lastChunkStatus(), 0, lastStatus.length);
            System.arraycopy(lastChunk, 0, last.rustcore$lastChunk(), 0, lastChunk.length);
        }
        for (LevelChunk c : around) {
            if (c == null) return null;
        }
        int at = HEADER + 5 * sections * SLOT;
        if (at > BUFFER) return null;
        for (int c = 0; c < 5; c++) {
            for (int s = 0; s < sections; s++) {
                boolean want = needed[s] || c == 0 && needed[s + 1];
                at = put(HEADER + (c * sections + s) * SLOT, at, want ? around[c].getSection(s) : null);
            }
        }
        int output = at + 4 * count;
        if (output + count > BUFFER) return null;
        long p = buffer + at;
        for (int s = 0; s < sections; s++) {
            if (!needed[s]) continue;
            for (int i = 0; i < marked[s].size(); i++, p += 4) {
                short m = marked[s].getShort(i);
                UNSAFE.putInt(p, index(m & 15, s << 4 | m >>> 4 & 15, m >>> 8 & 15));
            }
        }
        UNSAFE.putInt(buffer, sections);
        UNSAFE.putInt(buffer + 4, count);
        UNSAFE.putInt(buffer + 8, at);
        UNSAFE.putInt(buffer + 12, output);
        int error = NativeLib.scan(buffer, output + count);
        if (error != 0) {
            RustCore.LOG.error("[ruby] the Rust scan failed with code {}", error);
            nativeErrors++;
            return null;
        }
        long[] bits = new long[sections * 64];
        for (int i = 0; i < count; i++) {
            if (UNSAFE.getByte(buffer + output + i) == 0) continue;
            int b = UNSAFE.getInt(buffer + at + 4L * i);
            bits[b >> 6] |= 1L << b;
        }
        return bits;
    }

    /** Copies one section behind the last one and returns the next free offset, always a multiple of 8. */
    private static int put(int slot, int at, LevelChunkSection section) {
        UNSAFE.putInt(buffer + slot, -1);
        if (section == null || section.hasOnlyAir()) return at;
        PalettedContainer.Data<BlockState> data = section.getStates().data;
        BitStorage storage = data.storage();
        Palette<BlockState> palette = data.palette();
        int bits = storage.getBits();
        int size = palette.getSize();
        // More than 8 bits is the global palette. Such sections are rare; their positions run the original tick.
        if (bits > 8 || size > 256 || storage.getClass() != (bits == 0 ? ZeroBitStorage.class : SimpleBitStorage.class)) return at;
        long[] words = storage.getRaw();
        int bytes = bits == 0 ? 0 : words.length * 8;
        if (bits != 0 && words.length != (4096 + 64 / bits - 1) / (64 / bits)) return at;
        if (at + bytes + 256 > BUFFER) return at;
        UNSAFE.copyMemory(words, Unsafe.ARRAY_LONG_BASE_OFFSET, null, buffer + at, bytes);
        int flags = at + bytes;
        for (int i = 0; i < size; i++) UNSAFE.putByte(buffer + flags + i, (byte) StateFlags.of(palette.valueFor(i)));
        UNSAFE.putInt(buffer + slot, bits);
        UNSAFE.putInt(buffer + slot + 4, at);
        UNSAFE.putInt(buffer + slot + 8, flags);
        UNSAFE.putInt(buffer + slot + 12, size);
        return flags + (size + 7 & ~7);
    }

    static void report(boolean force) {
        long now = System.nanoTime();
        if (chunks == reportedChunks || !force && now - lastReport < 10_000_000_000L) return;
        lastReport = now;
        reportedChunks = chunks;
        RustCore.LOG.info("[ruby] {} chunks={} us/chunk={} scanUs/chunk={} positions={} skipped={} original={} rechecked={} missed={} rustUnknown={} scans={} mismatches={}",
            mode, chunks, nanos / 1000 / chunks, scanNanos / 1000 / chunks, positions, skipped, original, rechecked, missed, rustUnknown, scans, mismatches);
        if (mode == Mode.SHADOW) RustCore.LOG.info("[ruby] fluids SHADOW {}", BUDGET);
    }

    private static Unsafe unsafe() {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}
