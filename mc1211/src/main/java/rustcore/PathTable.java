package rustcore;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.ArrayVoxelShape;
import net.minecraft.world.phys.shapes.CubeVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import rustcore.mixin.BlockShapeAccess;
import rustcore.mixin.VoxelShapeAccess;
import rustcore.mixin.WalkNodeEvaluatorAccess;
import rustcore.ordered.BlockEpoch;
import rustcore.ordered.OrderedFlag;
import sun.misc.Unsafe;

/**
 * What each block state means for a walking mob. The real methods are asked once per state, with a world, a place and a mob
 * that refuse to answer: whatever needs one of them is marked unknown. Same layout as State in path.rs. Server thread only.
 *
 * <p>With -Druby.ordered=on or audit any thread may use it: inserts take a lock, lookups
 * ({@link #known}, {@link #stateOrNull}) take none, and {@link #clear} puts a new table in place and raises the generation, so a
 * reader that still holds the old one sees either table and its read set notices the generation. Old memory is freed through
 * BlockEpoch only when no pinned reader can reach it. With the switch off every line runs as before.
 */
final class PathTable {
    private static final int MAX = 65535;
    private static final int SIZE = 40;
    private static final byte UNKNOWN = -1;
    /** An adjacent type: nothing answered, the scan goes on. NONE in path.rs. */
    private static final byte NONE = -2;
    private static final byte EMPTY = 0, FULL = 1, CUBOID = 2, VOXELS = 3, UNSAFE = 4, MERGED = 5;
    private static final int LARGE = 1, IS_WATER = 2, FLOOR_UNSAFE = 4, PISTON = 8;
    /** Thinner shapes are compared in another way. */
    private static final double THIN = 4.0E-7;
    private static final String RADIUM_SHAPES = "me.jellysquid.mods.lithium.common.shapes.";
    private static final Unsafe U = SettledFluids.UNSAFE;

    private static final Reference2IntOpenHashMap<BlockState> IDS = new Reference2IntOpenHashMap<>();
    private static final List<BlockState> STATES = new ArrayList<>();
    /** Many states share a shape. */
    private static final Reference2LongOpenHashMap<VoxelShape> BOXES = new Reference2LongOpenHashMap<>();

    static volatile long address;
    /** Never 0, which marks a section copy as outdated. Volatile: read by every thread under ordered. */
    static volatile int generation;
    /** Ordered only: inserts and clear. */
    private static final Object LOCK = new Object();
    /** Ordered only: lock-free lookups. */
    private static final ConcurrentHashMap<BlockState, Integer> KNOWN = OrderedFlag.ON ? new ConcurrentHashMap<>() : null;
    /** Ordered only: the states by number, published after the entry was written. */
    private static volatile BlockState[] byId = new BlockState[0];
    private static volatile int published;

    static {
        IDS.defaultReturnValue(-1);
    }

    private PathTable() {}

    static int size() {
        if (OrderedFlag.ON) return published;
        return STATES.size();
    }

    static BlockState state(int id) {
        if (OrderedFlag.ON) return stateOrNull(id);
        return STATES.get(id);
    }

    /** The state with this number, or null when it has none (ordered: any thread, no lock). */
    static BlockState stateOrNull(int id) {
        if (!OrderedFlag.ON) return id >= 0 && id < STATES.size() ? STATES.get(id) : null;
        BlockState[] all = byId;
        return id >= 0 && id < all.length ? all[id] : null;
    }

    /** Tags decide many types, so a reload starts again. No search may run. */
    static void clear() {
        if (OrderedFlag.ON) {
            synchronized (LOCK) {
                clearOrdered();
            }
            return;
        }
        if (address == 0) address = U.allocateMemory((long) MAX * SIZE);
        IDS.clear();
        STATES.clear();
        BOXES.values().forEach(U::freeMemory);
        BOXES.clear();
        generation++;
        // Number 0 is also what Rust reads where no chunk is loaded.
        id(Blocks.AIR.defaultBlockState());
    }

    /** Ordered: a search, a fill or a slab on another thread may still read the old table, its shapes and its numbers. */
    private static void clearOrdered() {
        long old = address;
        address = U.allocateMemory((long) MAX * SIZE);
        BlockEpoch.defer(old);
        BOXES.values().forEach(BlockEpoch::defer);
        BOXES.clear();
        IDS.clear();
        STATES.clear();
        KNOWN.clear();
        byId = new BlockState[64];
        published = 0;
        generation++;
        BlockEpoch.bump();
        idOrdered(Blocks.AIR.defaultBlockState());
    }

    /** -1 when the table is full. */
    static int id(BlockState state) {
        if (OrderedFlag.ON) {
            Integer known = KNOWN.get(state);
            if (known != null) return known;
            synchronized (LOCK) {
                return idOrdered(state);
            }
        }
        int id = IDS.getInt(state);
        if (id >= 0 || STATES.size() == MAX) return id;
        id = STATES.size();
        fill(state, address + (long) id * SIZE);
        STATES.add(state);
        IDS.put(state, id);
        return id;
    }

    /** Under LOCK. The entry is written before the number is published, so a reader that has the number sees the entry. */
    private static int idOrdered(BlockState state) {
        int id = IDS.getInt(state);
        if (id >= 0 || STATES.size() == MAX) return id;
        id = STATES.size();
        fill(state, address + (long) id * SIZE);
        STATES.add(state);
        IDS.put(state, id);
        BlockState[] all = byId;
        if (id >= all.length) all = java.util.Arrays.copyOf(all, Math.min(MAX, Math.max(64, all.length * 2)));
        all[id] = state;
        byId = all;
        published = id + 1;
        KNOWN.put(state, id);
        return id;
    }

    /** The number of a state the table already has, else -1. Asks no block code, so it is safe inside a block write. */
    static int known(BlockState state) {
        if (OrderedFlag.ON) {
            Integer id = KNOWN.get(state);
            return id == null ? -1 : id;
        }
        return IDS.getInt(state);
    }

    /** Whether this state can count outside its own cell. */
    static boolean wide(int id) {
        return (U.getByte(address + (long) id * SIZE + 3) & (LARGE | PISTON)) != 0;
    }

    private static void fill(BlockState state, long at) {
        int flags = 0;
        double floor = 0;
        if (state.hasLargeCollisionShape()) flags |= LARGE;
        if (state.getFluidState().is(FluidTags.WATER)) flags |= IS_WATER;
        if (state.is(Blocks.MOVING_PISTON)) flags |= PISTON;
        VoxelShape plain = state.getBlock().hasDynamicShape() ? null : ask(() -> state.getCollisionShape(new OneBlock(state, 0, 64, 0, false), new BlockPos(0, 64, 0)));
        if (plain == null) flags |= FLOOR_UNSAFE;
        else if (!plain.isEmpty()) floor = plain.max(Direction.Axis.Y);

        U.setMemory(at, SIZE, (byte) 0);
        U.putByte(at, raw(state));
        U.putByte(at + 1, adjacent(state));
        U.putByte(at + 2, collision(state, at));
        U.putByte(at + 3, (byte) flags);
        U.putDouble(at + 8, floor);
    }

    private static byte raw(BlockState state) {
        byte first = UNKNOWN;
        for (BlockPos pos : new BlockPos[] {new BlockPos(0, 0, 0), new BlockPos(1237, 71, -4519), new BlockPos(-806, -33, 95)}) {
            PathType type = ask(() -> WalkNodeEvaluatorAccess.rustcore$fromState(new OneBlock(state, pos.getX(), pos.getY(), pos.getZ(), false), pos));
            byte number = number(type);
            if (number == UNKNOWN || first != UNKNOWN && first != number) return UNKNOWN;
            first = number;
        }
        return first;
    }

    /** Vanilla stops at the first neighbour with any answer, OPEN included, so "no answer" is stored as NONE. */
    private static byte adjacent(BlockState state) {
        if (state.isAir()) return NONE;
        PathType[] both = ask(() -> {
            // Forge: getAdjacentBlockPathType must be the one of IForgeBlock, and the fluid's a field. Fabric has no such method.
            if (!Platform.get().plainAdjacentPathType(state)) return null;
            // WALKABLE is what vanilla passes.
            return new PathType[] {neighbours(state, PathType.WALKABLE), neighbours(state, PathType.BLOCKED)};
        });
        if (both == null) return UNKNOWN;
        // The hooks do not read the type passed in, so only the end of checkNeighbourBlocks gives it back.
        if (both[0] == PathType.WALKABLE && both[1] == PathType.BLOCKED) return NONE;
        return both[0] == both[1] ? number(both[0]) : UNKNOWN;
    }

    /** The first of the 24 neighbours is this state, the others are air. 1.21: the neighbours are read through a PathfindingContext. */
    private static PathType neighbours(BlockState state, PathType original) throws InstantiationException {
        return WalkNodeEvaluator.checkNeighbourBlocks(OneBlockContext.of(new OneBlock(state, -1, 63, -1, true)), 0, 64, 0, original);
    }

    /**
     * A PathfindingContext without a mob: its constructor needs one (for the level's PathTypeCache and the mob's position), so it is made
     * without running a constructor. It reads the type of each block uncached, which is what the cache would hold
     * (PathfindingContext.getPathTypeFromState without a cache), and refuses the mob's position.
     */
    private static final class OneBlockContext extends PathfindingContext {
        private OneBlock level;

        private OneBlockContext() {
            super(null, null);
            throw new AssertionError();
        }

        static OneBlockContext of(OneBlock level) throws InstantiationException {
            OneBlockContext context = (OneBlockContext) U.allocateInstance(OneBlockContext.class);
            context.level = level;
            // NeoForge's checkNeighbourBlocks asks the block at currentEvalPos() (the context's MutableBlockPos, which allocateInstance
            // leaves null) for its adjacent hooks: without it every state but air came out unknown on NeoForge.
            if (!PathTypeMirror.newEvalPos(context)) throw new InstantiationException("ruby: no MutableBlockPos in PathfindingContext");
            return context;
        }

        /** As PathfindingContext.getPathTypeFromState without a cache: on NeoForge the position stays in the context's MutableBlockPos. */
        @Override
        public PathType getPathTypeFromState(int x, int y, int z) {
            BlockPos pos = PathTypeMirror.evalPos(this, x, y, z);
            if (pos == null) throw new NoAnswer();
            return WalkNodeEvaluatorAccess.rustcore$fromState(level, pos);
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return level.getBlockState(pos);
        }

        @Override
        public CollisionGetter level() {
            return level;
        }

        @Override
        public BlockPos mobPosition() {
            return level.<BlockPos>refuse();
        }
    }

    /** Mods can add types. Only Java knows what those mean. */
    private static byte number(PathType type) {
        return type == null || type.ordinal() >= PathGates.KNOWN_TYPES ? UNKNOWN : (byte) type.ordinal();
    }

    private static byte collision(BlockState state, long at) {
        Block block = state.getBlock();
        // Only a mob that can stand on fluids sees more than an empty shape, and such a mob stays in Java (PathGates.standsOnFluid).
        if (block instanceof LiquidBlock && !PathGates.overrides(block.getClass(), LiquidBlock.class, PathGates.COLLISION_SHAPE)) return EMPTY;
        Nobody nobody = new Nobody();
        VoxelShape shape = ask(() -> collisionShape(block, state, nobody));
        if (shape == null || nobody.asked) return UNSAFE;
        if (shape.isEmpty()) return EMPTY;
        if (shape == Shapes.block()) return FULL;
        for (Direction.Axis axis : Direction.Axis.values()) {
            if (!(shape.max(axis) - shape.min(axis) > THIN)) return UNSAFE;
        }
        String name = shape.getClass().getName();
        boolean cuboid = name.equals(RADIUM_SHAPES + "VoxelShapeSimpleCube") || name.equals(RADIUM_SHAPES + "VoxelShapeAlignedCuboid");
        if (cuboid && !PathGates.radiumShapes || !cuboid && shape.getClass() != ArrayVoxelShape.class && shape.getClass() != CubeVoxelShape.class) return UNSAFE;
        if (!PathGates.radiumShapes) {
            VoxelShapeAccess access = (VoxelShapeAccess) shape;
            DiscreteVoxelShape cells = access.rustcore$shape();
            int x = cells.getXSize(), y = cells.getYSize(), z = cells.getZSize();
            if (x > 64 || y > 64 || z > 64) return UNSAFE;
            long data = BOXES.getLong(shape);
            if (data == 0) BOXES.put(shape, data = cells(shape, access, cells, x, y, z));
            U.putInt(at + 4, x | y << 8 | z << 16);
            U.putLong(at + 16, data);
            return MERGED;
        }
        long boxes = BOXES.getLong(shape);
        if (boxes == 0) BOXES.put(shape, boxes = boxes(shape, cuboid));
        U.putInt(at + 4, (int) U.getLong(boxes));
        U.putLong(at + 16, boxes + 8);
        return cuboid ? CUBOID : VOXELS;
    }

    /** The block itself is asked, not the state: what mods add to the state's method is checked in PathGates. */
    private static VoxelShape collisionShape(Block block, BlockState state, Nobody nobody) {
        // 1.21: protected in BlockBehaviour, so through an invoker.
        return ((BlockShapeAccess) block).rustcore$collisionShape(state, new Nowhere(nobody), new NoPlace(nobody), nobody);
    }

    /** The outer corners, the borders of the cells on each axis, then for each x and y which cells along z are full. */
    private static long cells(VoxelShape shape, VoxelShapeAccess access, DiscreteVoxelShape cells, int x, int y, int z) {
        long data = U.allocateMemory(8L * (6 + x + y + z + 3 + x * y)), at = data;
        for (Direction.Axis axis : Direction.Axis.values()) {
            U.putDouble(at, shape.min(axis));
            U.putDouble(at + 24, shape.max(axis));
            at += 8;
        }
        at += 24;
        for (Direction.Axis axis : Direction.Axis.values()) {
            DoubleList borders = access.rustcore$coords(axis);
            for (int i = 0; i <= cells.getSize(axis); i++, at += 8) U.putDouble(at, borders.getDouble(i));
        }
        for (int i = 0; i < x; i++) {
            for (int j = 0; j < y; j++, at += 8) {
                long full = 0;
                for (int k = 0; k < z; k++) if (cells.isFull(i, j, k)) full |= 1L << k;
                U.putLong(at, full);
            }
        }
        return data;
    }

    /** The number of boxes, then their corners. */
    private static long boxes(VoxelShape shape, boolean cuboid) {
        List<double[]> list = new ArrayList<>();
        if (cuboid) {
            list.add(new double[] {
                shape.min(Direction.Axis.X), shape.min(Direction.Axis.Y), shape.min(Direction.Axis.Z),
                shape.max(Direction.Axis.X), shape.max(Direction.Axis.Y), shape.max(Direction.Axis.Z)});
        } else {
            shape.forAllBoxes((a, b, c, d, e, f) -> list.add(new double[] {a, b, c, d, e, f}));
        }
        long boxes = U.allocateMemory(8 + 48L * list.size());
        U.putLong(boxes, list.size());
        for (int i = 0; i < list.size(); i++) {
            for (int j = 0; j < 6; j++) U.putDouble(boxes + 8 + 48L * i + 8L * j, list.get(i)[j]);
        }
        return boxes;
    }

    private interface Question<T> {
        T ask() throws Exception;
    }

    /** Null when there is no answer without a world. */
    private static <T> T ask(Question<T> question) {
        try {
            return question.ask();
        } catch (Exception | LinkageError e) {
            return null;
        }
    }

    private static final class NoAnswer extends RuntimeException {
        NoAnswer() {
            super("ruby: depends on the world", null, false, false);
        }
    }

    private static class Nowhere implements CollisionGetter {
        private final Nobody nobody;

        Nowhere(Nobody nobody) {
            this.nobody = nobody;
        }

        <T> T refuse() {
            if (nobody != null) nobody.asked = true;
            throw new NoAnswer();
        }

        @Override
        public WorldBorder getWorldBorder() {
            return refuse();
        }

        @Override
        public BlockGetter getChunkForCollisions(int x, int z) {
            return refuse();
        }

        @Override
        public List<VoxelShape> getEntityCollisions(Entity entity, AABB box) {
            return refuse();
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return refuse();
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return refuse();
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return refuse();
        }

        @Override
        public int getHeight() {
            return this.<Integer>refuse();
        }

        @Override
        public int getMinY() {
            return this.<Integer>refuse();
        }
    }

    private static final class OneBlock extends Nowhere {
        private final BlockState state;
        private final int x, y, z;
        private final boolean airAround;

        OneBlock(BlockState state, int x, int y, int z, boolean airAround) {
            super(null);
            this.state = state;
            this.x = x;
            this.y = y;
            this.z = z;
            this.airAround = airAround;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            if (pos.getX() == x && pos.getY() == y && pos.getZ() == z) return state;
            return airAround ? Blocks.AIR.defaultBlockState() : refuse();
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }
    }

    private static final class NoPlace extends BlockPos {
        private final Nobody nobody;

        NoPlace(Nobody nobody) {
            super(0, 0, 0);
            this.nobody = nobody;
        }

        private int refuse() {
            // Null while the constructor of BlockPos runs.
            if (nobody == null) return 0;
            nobody.asked = true;
            throw new NoAnswer();
        }

        /** Cable Facades looks up every place in a map that stays empty on a dedicated server. */
        @Override
        public int hashCode() {
            boolean facades = StackWalker.getInstance().walk(frames -> frames.limit(6).anyMatch(f -> f.getClassName().equals("com.portingdeadmods.cable_facades.utils.ClientFacadeManager")));
            return facades ? 0 : refuse();
        }

        @Override
        public int getX() {
            return refuse();
        }

        @Override
        public int getY() {
            return refuse();
        }

        @Override
        public int getZ() {
            return refuse();
        }
    }

    /** Also remembers that it was asked, in case a block catches the exception. */
    private static final class Nobody extends EntityCollisionContext {
        boolean asked;

        Nobody() {
            super(false, false, -Double.MAX_VALUE, ItemStack.EMPTY, false, null);
        }

        private boolean refuse() {
            asked = true;
            throw new NoAnswer();
        }

        @Override
        public boolean isPlacement() {
            return refuse();
        }

        @Override
        public boolean isHoldingItem(Item item) {
            return refuse();
        }

        @Override
        public boolean alwaysCollideWithFluid() {
            return refuse();
        }

        @Override
        public boolean canStandOnFluid(FluidState above, FluidState fluid) {
            return refuse();
        }

        @Override
        public boolean isDescending() {
            return refuse();
        }

        @Override
        public boolean isAbove(VoxelShape shape, BlockPos pos, boolean otherwise) {
            return refuse();
        }

        @Override
        public Entity getEntity() {
            refuse();
            return null;
        }
    }
}
