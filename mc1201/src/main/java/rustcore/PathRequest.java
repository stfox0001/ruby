package rustcore;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.phys.AABB;
import rustcore.mixin.NodeEvaluatorAccess;
import rustcore.mixin.RegionAccess;
import sun.misc.Unsafe;

/**
 * The 424-byte request of a Rust path search (Request1211 in path.rs: the 1.20.6 rules, 26 path types, the copy of the level's PathTypeCache), written in one place so that the use site in PathSearch and the
 * prediction of ordered parallel (rustcore.ordered.PathSpec) write the same bytes for the same search. Also what rustcore.ordered
 * needs of the native copies, which belong to this package: column addresses and the state table.
 */
public final class PathRequest {
    public static final int SIZE = 424;
    /**
     * HEADER_1211 in path.rs: the first eight bytes, which select the 1.20.6 rules. A 1.20.1 request has the mob's x there, always
     * finite; this is a NaN.
     */
    private static final long HEADER_1211 = 0x7FF4_5255_4259_1211L;
    /** Most chunks of one search, as the column buffers are sized. */
    public static final int MAX_CHUNKS = 4096;
    private static final Unsafe U = SettledFluids.UNSAFE;
    private static final PathType[] TYPES = PathType.values();

    private PathRequest() {}

    /**
     * Writes the request at {@code at}. {@code evaluator} is prepared for {@code mob} on {@code region}, as PathFinder.findPath leaves
     * it before its inner search. Returns null, or why the search is Java's (a number not finite, no copy of the cache, a cached type that
     * its block no longer has in the lookups of the rail rule).
     */
    static String write(long at, Mob mob, NodeEvaluator evaluator, ServerLevel level, PathNavigationRegion region, boolean skipNeighbours, float range, int reach, int limit, Node start,
        Target target) {
        NodeEvaluatorAccess access = (NodeEvaluatorAccess) evaluator;
        AABB box = mob.getBoundingBox();
        ChunkAccess[][] chunks = ((RegionAccess) region).rustcore$chunks();
        int firstX = ((RegionAccess) region).rustcore$x(), firstZ = ((RegionAccess) region).rustcore$z();
        U.putLong(at, HEADER_1211);
        Writer w = new Writer(at + 8);
        w.put(mob.getX());
        w.put(mob.getY());
        w.put(mob.getZ());
        w.put(box.minX);
        w.put(box.minY);
        w.put(box.minZ);
        w.put(box.maxX);
        w.put(box.maxY);
        w.put(box.maxZ);
        for (int i = 0; i < PathGates.KNOWN_TYPES; i++) w.put(mob.getPathfindingMalus(TYPES[i]));
        for (int i = 0; i < PathGates.KNOWN_TYPES; i++) w.put(TYPES[i].getMalus());
        w.put(mob.getBbWidth());
        w.put(mob.getBbHeight());
        w.put(Platform.get().stepHeight(mob));
        w.put(range);
        w.put(start.costMalus);
        w.put(access.rustcore$width());
        w.put(access.rustcore$height());
        w.put(access.rustcore$depth());
        w.put(reach);
        w.put(limit);
        w.put(mob.getMaxFallDistance());
        w.put(evaluator.canPassDoors() ? 1 : 0);
        w.put(evaluator.canOpenDoors() ? 1 : 0);
        w.put(evaluator.canFloat() ? 1 : 0);
        w.put(evaluator.canWalkOverFences() ? 1 : 0);
        w.put(skipNeighbours ? 1 : 0);
        PathType rail = rail(evaluator, region, mob);
        if (rail == null) return "old path type in the cache";
        w.put(rail.ordinal());
        w.put(level.getMinBuildHeight());
        w.put(level.getSectionsCount());
        w.put(firstX);
        w.put(firstZ);
        w.put(chunks.length);
        w.put(chunks[0].length);
        w.put(start.x);
        w.put(start.y);
        w.put(start.z);
        w.put(start.type.ordinal());
        w.put(target.x);
        w.put(target.y);
        w.put(target.z);
        w.put(PathTable.generation);
        // The padding, so that equal searches give equal bytes (PathSpec compares all of them).
        w.put(0);
        long cache = PathTypeMirror.address(level);
        if (cache == 0) return "no copy of the path type cache";
        w.put(cache);
        return w.finite ? null : "endless numbers";
    }

    /**
     * What a RAIL inside the mob's box becomes, as 1.20.6 WalkNodeEvaluator.getPathTypeWithinMobBB decides it: UNPASSABLE_RAIL unless the
     * path type at the mob's block or the one below it is RAIL (1.20.1 asked instanceof BaseRailBlock of those two blocks instead). Uses
     * the evaluator's own getPathType on the search's region. The original asks only when it meets a rail, so the lookups here go through
     * a context that stores nothing in the level's PathTypeCache but answers from it as the original would (PathTypeMirror.Peek). Null when
     * an answer came from a cached type that the block no longer has: then the original may see another one by the time it asks.
     */
    private static PathType rail(NodeEvaluator evaluator, PathNavigationRegion region, Mob mob) {
        PathTypeMirror.Peek context = new PathTypeMirror.Peek(region, mob);
        BlockPos pos = mob.blockPosition();
        PathType rail = PathType.RAIL;
        if (evaluator.getPathType(context, pos.getX(), pos.getY(), pos.getZ()) != PathType.RAIL
            && evaluator.getPathType(context, pos.getX(), pos.getY() - 1, pos.getZ()) != PathType.RAIL) {
            rail = PathType.UNPASSABLE_RAIL;
        }
        return context.stale ? null : rail;
    }

    /**
     * Writes the column list of the region's chunks at {@code at} (x first, then z; 0 where no chunk is loaded) and remembers the chunks
     * in {@code keep} when it is not null, so their native memory stays alive. Returns null, or why Rust cannot search there.
     */
    static String columns(long at, ChunkAccess[][] chunks, int sections, Object[] keep) {
        int width = chunks.length, depth = chunks[0].length;
        if (width * depth > MAX_CHUNKS) return "large region";
        for (int i = 0; i < width; i++) {
            for (int j = 0; j < depth; j++) {
                ChunkAccess chunk = chunks[i][j];
                long address = 0;
                if (chunk != null && chunk.getClass() == LevelChunk.class) address = PathColumn.of((LevelChunk) chunk, sections).address;
                else if (chunk != null) return "chunk " + chunk.getClass().getName();
                if (keep != null) keep[i * depth + j] = chunk;
                U.putLong(at + 8L * (i * depth + j), address);
            }
        }
        return null;
    }

    /**
     * For slabs (owner thread only): the address of the chunk's column list after the given sections were brought up to date, or 0 when
     * the state table is full. Reads only the chunk that the caller already holds; loads nothing.
     */
    public static long column(LevelChunk chunk, int sections, int lowestSection, int highestSection) {
        PathColumn column = PathColumn.of(chunk, sections);
        for (int s = Math.max(0, lowestSection); s <= Math.min(sections - 1, highestSection); s++) if (!column.refresh(chunk, s)) return 0;
        return column.address;
    }

    /** The state table that look and path calls get: its address. Read it on the owner thread, with {@link #states()} and {@link #generation()}. */
    public static long states() {
        return PathTable.address;
    }

    public static int statesLength() {
        return PathTable.size();
    }

    public static int generation() {
        return PathTable.generation;
    }

    /** The block state of a state id, as the chunk holds it. */
    public static net.minecraft.world.level.block.state.BlockState state(int id) {
        return PathTable.state(id);
    }

    /** Whether the Rust path search is ready (library, rules, tables). */
    public static boolean ready() {
        return PathSearch.ready();
    }

    public static Unsafe unsafe() {
        return U;
    }

    /**
     * Kind pathspec (plan 5.3): writes the request and column list that {@code mob.getNavigation().moveTo(target, speed)} would give
     * the Rust search if it ran now, as GroundPathNavigation.createPath(entity, 1), PathNavigation.createPath and PathFinder.findPath
     * prepare it. Owner thread only; reads blocks only through a PathNavigationRegion, so no chunk is loaded; changes no game object (a
     * fresh evaluator is prepared without the mob's onPathfindingStart hook). Returns the number of columns, or 0 when the search
     * would not run or not run in Rust. A wrong guess is only a miss: the use site compares the whole request first.
     */
    public static int predict(Mob mob, net.minecraft.world.entity.LivingEntity target, long request, long columns, int capacity, Object[] keep) {
        try {
            return Prediction.gather(mob, target, request, columns, capacity, keep);
        } catch (RuntimeException | LinkageError e) {
            return 0;
        }
    }

    /** Apart, so its accessors (applied only with kind pathspec on) are loaded only when a prediction runs. */
    private static final class Prediction {
        static int gather(Mob mob, net.minecraft.world.entity.LivingEntity entity, long request, long columns, int capacity, Object[] keep) {
            if (!PathGates.RUST_RULES || !PathSearch.ready() || !(mob.level() instanceof ServerLevel level) || level.isDebug()) return 0;
            if (!(mob.getNavigation() instanceof net.minecraft.world.entity.ai.navigation.GroundPathNavigation navigation)
                || navigation.getClass() != net.minecraft.world.entity.ai.navigation.GroundPathNavigation.class) {
                return 0;
            }
            if (!(navigation instanceof rustcore.mixin.ordered.PathSpecNavigationAccess nav)) return 0;
            net.minecraft.world.level.pathfinder.PathFinder finder = nav.rustcore$finder();
            NodeEvaluator real = navigation.getNodeEvaluator();
            if (finder.getClass() != net.minecraft.world.level.pathfinder.PathFinder.class || real.getClass() != net.minecraft.world.level.pathfinder.WalkNodeEvaluator.class) return 0;
            if (!(finder instanceof rustcore.mixin.ordered.PathSpecFinderAccess limits)) return 0;
            if (!PathGates.plainMob(mob) || PathGates.standsOnFluid(mob) || mob.getBoundingBox().getClass() != AABB.class) return 0;
            // PathNavigation.createPath(Set, 8, false, 1, followRange): its early returns.
            if (mob.getY() < level.getMinBuildHeight()) return 0;
            if (!(mob.onGround() || mob.isInWaterOrBubble() || mob.isInLava() || mob.isPassenger())) return 0;
            float range = (float) mob.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.FOLLOW_RANGE);
            BlockPos from = mob.blockPosition();
            int i = (int) (range + 8.0F);
            PathNavigationRegion region = new PathNavigationRegion(level, from.offset(-i, -i, -i), from.offset(i, i, i));
            // GroundPathNavigation.createPath(BlockPos, int) for the usual case: the target stands on something. Anything else is a miss.
            BlockPos at = entity.blockPosition();
            if (!region.getBlockState(at).isAir() || region.getBlockState(at.below()).isAir() || at.getY() - 1 <= level.getMinBuildHeight()) return 0;
            net.minecraft.world.level.pathfinder.Path old = navigation.getPath();
            if (old != null && !old.isDone() && at.equals(navigation.getTargetPos())) return 0;

            ChunkAccess[][] chunks = ((RegionAccess) region).rustcore$chunks();
            if (chunks.length * chunks[0].length > capacity) return 0;
            if (columns(columns, chunks, level.getSectionsCount(), keep) != null) return 0;

            // PathFinder.findPath: prepare (without the mob's hook), start, goal.
            net.minecraft.world.level.pathfinder.WalkNodeEvaluator evaluator = new net.minecraft.world.level.pathfinder.WalkNodeEvaluator();
            evaluator.setCanPassDoors(real.canPassDoors());
            evaluator.setCanOpenDoors(real.canOpenDoors());
            evaluator.setCanFloat(real.canFloat());
            evaluator.setCanWalkOverFences(real.canWalkOverFences());
            if (!(evaluator instanceof rustcore.mixin.ordered.PathSpecEvaluatorAccess prepare)) return 0;
            try {
                if (PathGates.switches(evaluator) != PathGates.switches(real)) return 0;
            } catch (IllegalAccessException e) {
                return 0;
            }
            // 1.20.6: what NodeEvaluator.prepare makes (currentContext), without WalkNodeEvaluator.prepare's onPathfindingStart.
            // A context that stores nothing in the level's PathTypeCache: the original search has not run yet (PathTypeMirror.Peek).
            PathTypeMirror.Peek peek = new PathTypeMirror.Peek(region, mob);
            prepare.rustcore$setContext(peek);
            prepare.rustcore$setMob(mob);
            prepare.rustcore$setWidth(net.minecraft.util.Mth.floor(mob.getBbWidth() + 1.0F));
            prepare.rustcore$setHeight(net.minecraft.util.Mth.floor(mob.getBbHeight() + 1.0F));
            prepare.rustcore$setDepth(net.minecraft.util.Mth.floor(mob.getBbWidth() + 1.0F));
            Node start = evaluator.getStart();
            if (start == null) return 0;
            Target goal = evaluator.getTarget(at.getX(), at.getY(), at.getZ()); // 1.20.6: getGoal became getTarget (same node lookup)
            boolean skip;
            try {
                skip = PathGates.skipsNeighbours(mob);
            } catch (Throwable e) {
                return 0;
            }
            int limit = (int) ((float) limits.rustcore$maxVisitedNodes() * nav.rustcore$multiplier());
            if (peek.stale || write(request, mob, evaluator, level, region, skip, range, 1, limit, start, goal) != null) return 0;
            return chunks.length * chunks[0].length;
        }
    }

    private static final class Writer {
        private long at;
        boolean finite = true;

        Writer(long at) {
            this.at = at;
        }

        void put(double value) {
            finite &= Double.isFinite(value);
            U.putDouble(at, value);
            at += 8;
        }

        void put(float value) {
            finite &= Float.isFinite(value);
            U.putFloat(at, value);
            at += 4;
        }

        void put(long value) {
            U.putLong(at, value);
            at += 8;
        }

        void put(int value) {
            U.putInt(at, value);
            at += 4;
        }
    }
}
