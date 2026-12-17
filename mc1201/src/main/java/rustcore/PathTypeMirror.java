package rustcore;

import it.unimi.dsi.fastutil.HashCommon;
import java.lang.ref.Cleaner;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import rustcore.mixin.WalkNodeEvaluatorAccess;
import sun.misc.Unsafe;

/**
 * 1.20.6: every raw path type of the original search goes through the level's PathTypeCache (4096 slots of a position and its type,
 * kept between searches), which only ServerLevel.sendBlockUpdated invalidates. It can therefore hold a type that the block no longer
 * has: a piston's moving block (placed without flag 2), a chunk that was not loaded when the type was read, setBlock without flag 2.
 * The original then uses the old type. The Rust search reads the blocks themselves, so it gets a copy of the cache (TypeCache in
 * path.rs, its address in the request) and leaves the search to Java where a slot holds another type for a position it reads.
 *
 * <p>The copy is kept by the mixins on PathTypeCache (rustcore.mixin.PathTypeMirrorMixin, and free.PathTypeCacheMixin under its lock
 * with free regions) on every compute and invalidate: 4096 positions (8 bytes each), then 4096 type ordinals ({@link #EMPTY} for null,
 * {@link #OTHER} for a type path.rs does not know). A slot is written as: type empty, position, type.
 *
 * <p>Not modelled: a search answered by Rust does not fill the cache as the original would (nor does it push other entries out), so the
 * cache can hold fewer old types afterwards than with the original alone.
 */
public final class PathTypeMirror {
    /** What PathTypeCache gets from the mixin. */
    public interface Holder {
        /** The address of the copy, or 0 without native memory access. */
        long rustcore$mirror();

        /** The cached type of this position (BlockPos.asLong), or null, without computing or storing anything. */
        PathType rustcore$peek(long pos);
    }

    public static final int SLOTS = 4096;
    private static final long KINDS = 8L * SLOTS;
    private static final byte EMPTY = (byte) 255, OTHER = (byte) 254;
    private static final Unsafe U = SettledFluids.UNSAFE;
    private static final Cleaner CLEANER = Cleaner.create();
    private PathTypeMirror() {}

    /** A new empty copy for {@code owner} (a PathTypeCache), freed when the owner is gone. */
    public static long allocate(Object owner) {
        if (U == null) return 0;
        long at = U.allocateMemory(KINDS + SLOTS);
        U.setMemory(at, KINDS, (byte) 0);
        U.setMemory(at + KINDS, SLOTS, EMPTY);
        CLEANER.register(owner, () -> U.freeMemory(at));
        return at;
    }

    /** The slot of a position, as PathTypeCache.index. */
    public static int slot(long pos) {
        return (int) HashCommon.mix(pos) & (SLOTS - 1);
    }

    /** PathTypeCache.compute stored {@code type} for {@code pos} in {@code slot}. */
    public static void put(long mirror, int slot, long pos, PathType type) {
        if (mirror == 0) return;
        int ordinal = type.ordinal();
        U.putByteVolatile(null, mirror + KINDS + slot, EMPTY);
        U.putLongVolatile(null, mirror + 8L * slot, pos);
        U.putByteVolatile(null, mirror + KINDS + slot, ordinal < PathGates.KNOWN_TYPES ? (byte) ordinal : OTHER);
    }

    /** PathTypeCache.invalidate set the slot's type to null. */
    public static void clear(long mirror, int slot) {
        if (mirror == 0) return;
        U.putByteVolatile(null, mirror + KINDS + slot, EMPTY);
    }

    /** The copy of the level's cache for the request, or 0 when the mixin is missing (then Rust must not search). */
    static long address(ServerLevel level) {
        return level.getPathTypeCache() instanceof Holder holder ? holder.rustcore$mirror() : 0;
    }

    /**
     * A PathfindingContext for the lookups Java makes for a Rust search outside the original's order (the rail rule of the request, the
     * start of a predicted search): it answers as the original's context would at this moment (the cached type where the level's cache
     * has one, else the block's), but stores nothing, so the cache stays as the original alone would leave it. {@link #stale} tells whether
     * an answer came from a cached type that the block no longer has.
     */
    static final class Peek extends PathfindingContext {
        private final Holder cache;
        boolean stale;

        Peek(CollisionGetter level, Mob mob) {
            super(level, mob);
            this.cache = mob.level() instanceof ServerLevel server && server.getPathTypeCache() instanceof Holder holder ? holder : null;
        }

        @Override
        public PathType getPathTypeFromState(int x, int y, int z) {
            BlockPos pos = new BlockPos(x, y, z);
            PathType fresh = WalkNodeEvaluatorAccess.rustcore$fromState(level(), pos);
            PathType cached = cache == null ? null : cache.rustcore$peek(pos.asLong());
            if (cached == null) return fresh;
            if (cached != fresh) stale = true;
            return cached;
        }
    }
}
