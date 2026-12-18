package rustcore;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.phys.AABB;
import rustcore.mixin.NodeEvaluatorAccess;
import rustcore.mixin.RegionAccess;
import rustcore.mixin.WalkNodeEvaluatorAccess;
import sun.misc.Unsafe;

/** Serializes the 400-byte Rust path-search request (matching Request in path.rs)
 * and exposes native column and state-table accessors for ordered parallel prediction. */
public final class PathRequest {
    public static final int SIZE = 400;
    public static final int MAX_CHUNKS = 4096;
    private static final Unsafe U = SettledFluids.UNSAFE;
    private static final BlockPathTypes[] TYPES = BlockPathTypes.values();

    private PathRequest() {}

    /** Writes the request at {@code at}; returns false if any value is non-finite (falls back to Java). */
    static boolean write(long at, Mob mob, NodeEvaluator evaluator, ServerLevel level, PathNavigationRegion region, boolean skipNeighbours, float range, int reach, int limit, Node start,
        Target target) {
        NodeEvaluatorAccess access = (NodeEvaluatorAccess) evaluator;
        AABB box = mob.getBoundingBox();
        ChunkAccess[][] chunks = ((RegionAccess) region).rustcore$chunks();
        int firstX = ((RegionAccess) region).rustcore$x(), firstZ = ((RegionAccess) region).rustcore$z();
        Writer w = new Writer(at);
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
        w.put(((WalkNodeEvaluatorAccess) evaluator).rustcore$evaluate(region, mob.blockPosition(), BlockPathTypes.RAIL).ordinal());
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
        return w.finite;
    }

    /** Writes chunk column addresses at {@code at} and pins chunks in {@code keep}; returns an error reason or null. */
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

    /** Owner thread only: refreshes the given sections of an already-held chunk and returns its column address, or 0 if full. */
    public static long column(LevelChunk chunk, int sections, int lowestSection, int highestSection) {
        PathColumn column = PathColumn.of(chunk, sections);
        for (int s = Math.max(0, lowestSection); s <= Math.min(sections - 1, highestSection); s++) if (!column.refresh(chunk, s)) return 0;
        return column.address;
    }

    /** State-table address; read on the owner thread alongside statesLength() and generation(). */
    public static long states() {
        return PathTable.address;
    }

    public static int statesLength() {
        return PathTable.size();
    }

    public static int generation() {
        return PathTable.generation;
    }

    public static net.minecraft.world.level.block.state.BlockState state(int id) {
        return PathTable.state(id);
    }

    public static boolean ready() {
        return PathSearch.ready();
    }

    public static Unsafe unsafe() {
        return U;
    }

    /** Owner thread only: builds a speculative request/columns pair without loading chunks or mutating game state.
     * Returns column count, or 0 if not eligible; the use site compares the full request before reusing it. */
    public static int predict(Mob mob, net.minecraft.world.entity.LivingEntity target, long request, long columns, int capacity, Object[] keep) {
        try {
            return Prediction.gather(mob, target, request, columns, capacity, keep);
        } catch (RuntimeException | LinkageError e) {
            return 0;
        }
    }

    /** Separate class so ordered-mode accessor interfaces load only when prediction runs. */
    private static final class Prediction {
        static int gather(Mob mob, net.minecraft.world.entity.LivingEntity entity, long request, long columns, int capacity, Object[] keep) {
            if (!PathSearch.ready() || !(mob.level() instanceof ServerLevel level) || level.isDebug()) return 0;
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
            if (mob.getY() < level.getMinBuildHeight()) return 0;
            if (!(mob.onGround() || mob.isInWaterOrBubble() || mob.isInLava() || mob.isPassenger())) return 0;
            float range = (float) mob.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.FOLLOW_RANGE);
            BlockPos from = mob.blockPosition();
            int i = (int) (range + 8.0F);
            PathNavigationRegion region = new PathNavigationRegion(level, from.offset(-i, -i, -i), from.offset(i, i, i));
            BlockPos at = entity.blockPosition();
            if (!region.getBlockState(at).isAir() || region.getBlockState(at.below()).isAir() || at.getY() - 1 <= level.getMinBuildHeight()) return 0;
            net.minecraft.world.level.pathfinder.Path old = navigation.getPath();
            if (old != null && !old.isDone() && at.equals(navigation.getTargetPos())) return 0;

            ChunkAccess[][] chunks = ((RegionAccess) region).rustcore$chunks();
            if (chunks.length * chunks[0].length > capacity) return 0;
            if (columns(columns, chunks, level.getSectionsCount(), keep) != null) return 0;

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
            prepare.rustcore$setLevel(region);
            prepare.rustcore$setMob(mob);
            prepare.rustcore$setWidth(net.minecraft.util.Mth.floor(mob.getBbWidth() + 1.0F));
            prepare.rustcore$setHeight(net.minecraft.util.Mth.floor(mob.getBbHeight() + 1.0F));
            prepare.rustcore$setDepth(net.minecraft.util.Mth.floor(mob.getBbWidth() + 1.0F));
            Node start = evaluator.getStart();
            if (start == null) return 0;
            Target goal = evaluator.getGoal(at.getX(), at.getY(), at.getZ());
            boolean skip;
            try {
                skip = PathGates.skipsNeighbours(mob);
            } catch (Throwable e) {
                return 0;
            }
            int limit = (int) ((float) limits.rustcore$maxVisitedNodes() * nav.rustcore$multiplier());
            if (!write(request, mob, evaluator, level, region, skip, range, 1, limit, start, goal)) return 0;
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

        void put(int value) {
            U.putInt(at, value);
            at += 4;
        }
    }
}
