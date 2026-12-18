package rustcore;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/** Decides whether the runtime pathfinding rules still match what path.rs implements. */
final class PathGates {
    // Runtime names: Mojang on Forge 50, intermediary on Fabric.
    static final String COLLISION_SHAPE = Platform.get().method("getCollisionShape");
    private static final String STAND_ON_FLUID = Platform.get().method("canStandOnFluid");
    private static final String MAX_FALL = Platform.get().method("getMaxFallDistance");
    private static final String MALUS = Platform.get().method("getPathfindingMalus");

    /** Ordinals must match path.rs. */
    private static final String TYPES = "BLOCKED OPEN WALKABLE WALKABLE_DOOR TRAPDOOR POWDER_SNOW DANGER_POWDER_SNOW FENCE LAVA WATER WATER_BORDER RAIL UNPASSABLE_RAIL "
        + "DANGER_FIRE DAMAGE_FIRE DANGER_OTHER DAMAGE_OTHER DOOR_OPEN DOOR_WOOD_CLOSED DOOR_IRON_CLOSED BREACH LEAVES STICKY_HONEY COCOA DAMAGE_CAUTIOUS DANGER_TRAPDOOR";

    static final int KNOWN_TYPES = 26;

    /**
     * Whether path.rs has the rules of this game version. True: path.rs has the 1.20.6 rules as a second rule set,
     * selected by the header that PathRequest writes; 1.20.1 requests keep the old ones. Shadow mode still compares every Rust answer with
     * the original search before Rust may answer alone. False would keep every search, predicted ones included, in Java.
     */
    static final boolean RUST_RULES = true;

    private static final Class<?>[] CLASSES = {
        PathFinder.class, NodeEvaluator.class, WalkNodeEvaluator.class, PathNavigationRegion.class, Node.class, Target.class, BinaryHeap.class,
        // 1.20.6: every block type of a search is read through these two.
        PathfindingContext.class, PathTypeCache.class,
        BlockCollisions.class, CollisionGetter.class, EntityCollisionContext.class, Shapes.class, LiquidBlock.class, BlockBehaviour.class, BlockBehaviour.BlockStateBase.class,
    };
    /** Mixins reviewed as harmless or ported to path.rs. */
    private static final Set<String> REVIEWED = Set.of(
        "hordelab.mixin.PathFinderMixin",
        "net.fabricmc.fabric.mixin.content.registry.LandPathNodeMakerMixin",
        "net.fabricmc.fabric.mixin.object.builder.AbstractBlockAccessor",
        "com.bawnorton.walkablerails.mixin.WalkNodeEvaluatorMixin",
        "com.corosus.mobtimizations.mixin.MixinWalkNodeEvaluator",
        "me.jellysquid.mods.lithium.mixin.ai.pathing.LandPathNodeMakerMixin",
        "me.jellysquid.mods.lithium.mixin.ai.pathing.ChunkCacheMixin",
        "me.jellysquid.mods.lithium.mixin.ai.pathing.AbstractBlockStateMixin",
        "me.jellysquid.mods.lithium.mixin.util.chunk_access.ChunkCacheMixin",
        "me.jellysquid.mods.lithium.mixin.util.block_tracking.AbstractBlockStateMixin",
        "me.jellysquid.mods.lithium.mixin.shapes.lazy_shape_context.EntityShapeContextMixin",
        "org.embeddedt.modernfix.common.mixin.perf.reduce_blockstate_cache_rebuilds.BlockStateBaseMixin",
        "malte0811.ferritecore.mixin.blockstatecache.BlockStateBaseMixin",
        "me.jellysquid.mods.lithium.mixin.shapes.specialized_shapes.VoxelShapesMixin",
        "me.jellysquid.mods.lithium.mixin.shapes.shape_merging.VoxelShapesMixin",
        "me.jellysquid.mods.lithium.mixin.shapes.optimized_matching.VoxelShapesMixin",
        "team.creative.creativecore.mixin.ShapesMixin",
        "com.portingdeadmods.cable_facades.mixins.BlockStateBaseMixin",
        "be.florens.expandability.mixin.fluidcollision.BlockStateBaseMixin",
        "me.wesley1808.servercore.mixin.optimizations.misc.PathFinderMixin",
        "toni.redirected.mixin.net.minecraft.world.level.pathfinder.NodeMixin",
        "toni.redirected.mixin.net.minecraft.world.level.pathfinder.TargetMixin",
        "net.kyrptonaught.customportalapi.mixin.portalLighters.FluidBlockPlacedMixin",
        "net.nikdo53.neobackports.mixin.BlockBehaviourMixin",
        "net.nikdo53.neobackports.mixin.BlockStateBaseMixin",
        "dev.latvian.mods.kubejs.core.mixin.common.BlockBehaviourMixin",
        "dev.latvian.mods.kubejs.core.mixin.common.BlockStateBaseMixin",
        "lv.id.bonne.animalpen.mixin.AquariumBlockCollisionPrevention",
        "me.muksc.tacztweaks.mixin.features.bullet_interactions.BlockBehaviourMixin",
        "sereneseasons.mixin.MixinBlockStateBase",
        "ca.spottedleaf.starlight.mixin.common.blockstate.BlockStateBaseMixin",
        "com.corosus.watut.mixin.BlockBehaviorUse",
        "blusunrize.immersiveengineering.mixin.coremods.AbstractBlockStateMixin",
        "org.violetmoon.quark.mixin.mixins.BlockBehaviourMixin");
    private static final String[] REVIEWED_LISTENERS = {
        "com.cozary.nameless_trinkets.items.trinkets.Nelumbo ", "com.cozary.nameless_trinkets.items.trinkets.DarkNelumbo ", "artifacts.forge.event.SwimEventsForge$$Lambda",
    };

    static boolean radiumShapes;
    static boolean radiumCounts;
    private static final List<Field> SWITCHES = new ArrayList<>();
    private static MethodHandle canAvoidHazards;
    private static final List<FluidState> SOURCES = new ArrayList<>();
    private static boolean customNpcs;

    private static final ClassValue<Boolean> PLAIN_MOB = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return !overrides(type, LivingEntity.class, STAND_ON_FLUID) && !overrides(type, Mob.class, MALUS)
                && (!overrides(type, Mob.class, MAX_FALL) || Creeper.class.isAssignableFrom(type) && !overrides(type, Creeper.class, MAX_FALL));
        }
    };

    private PathGates() {}

    /** Unreviewed mixins/listeners that require stricter shadow verification before trusting Rust results. */
    static final List<String> UNREAD = new ArrayList<>();

    static volatile boolean lanOpen;

    /** Returns blocking incompatibilities that disable Rust pathfinding. */
    static List<String> problems() {
        UNREAD.clear();
        List<String> problems = new ArrayList<>();
        if (!Platform.get().dedicatedServer() && !lanOpen) problems.add("not a dedicated server");
        StringBuilder types = new StringBuilder();
        for (PathType type : PathType.values()) types.append(types.isEmpty() ? "" : " ").append(type.name());
        if (!(types + " ").startsWith(TYPES + " ")) problems.add("other path types: " + types);
        try {
            if (!declares(LivingEntity.class, STAND_ON_FLUID) || !declares(Mob.class, MAX_FALL) || !declares(Mob.class, MALUS) || !declares(LiquidBlock.class, COLLISION_SHAPE)) {
                problems.add("other method names");
            }
        } catch (LinkageError | RuntimeException e) {
            problems.add("cannot read the mob methods: " + e);
        }
        radiumShapes = radiumCounts = false;
        SWITCHES.clear();
        for (Class<?> type : new Class<?>[] {NodeEvaluator.class, WalkNodeEvaluator.class}) {
            Field[] fields;
            try {
                fields = type.getDeclaredFields();
            } catch (LinkageError | RuntimeException e) {
                problems.add("cannot read " + type.getSimpleName() + ": " + e);
                continue;
            }
            for (Field field : fields) {
                if (Modifier.isStatic(field.getModifiers()) || field.getName().startsWith(Platform.get().gameFieldPrefix()) || field.getType() != boolean.class && !field.getType().isEnum()) continue;
                field.setAccessible(true);
                SWITCHES.add(field);
            }
        }
        for (Class<?> type : CLASSES) {
            Method[] methods;
            try {
                methods = type.getDeclaredMethods();
            } catch (LinkageError | RuntimeException e) {
                problems.add("cannot read " + type.getSimpleName() + ": " + e);
                continue;
            }
            for (Method method : methods) {
                MixinMerged merged = method.getAnnotation(MixinMerged.class);
                if (merged == null) continue;
                if (merged.mixin().startsWith("me.jellysquid.mods.lithium.mixin.shapes.optimized_matching.")) radiumShapes = true;
                // Lithium for 1.21 lives in net.caffeinemc.mods.lithium. Only this careful flag reads the new name: its shape comparison
                // (radiumShapes) was not ported for that version, so its mixins stay unread and must prove themselves.
                if (merged.mixin().startsWith("me.jellysquid.mods.lithium.mixin.ai.pathing.") || merged.mixin().startsWith("net.caffeinemc.mods.lithium.mixin.ai.pathing.")) radiumCounts = true;
                if (!REVIEWED.contains(merged.mixin()) && !merged.mixin().startsWith("rustcore.")) {
                    // Cancelling PathFinder.findPath at HEAD would bypass other mods' handlers, so reject them outright.
                    boolean handler = type == PathFinder.class && !method.isAnnotationPresent(Accessor.class) && !method.isAnnotationPresent(Invoker.class);
                    (handler ? problems : UNREAD).add(merged.mixin() + " in " + type.getSimpleName() + "." + method.getName());
                }
            }
        }
        SOURCES.clear();
        for (Block block : BuiltInRegistries.BLOCK) {
            if (!(block instanceof LiquidBlock)) continue;
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                FluidState fluid = state.getValue(LiquidBlock.LEVEL) == 0 ? state.getFluidState() : null;
                if (fluid != null && SOURCES.stream().noneMatch(f -> f == fluid)) SOURCES.add(fluid);
            }
        }
        customNpcs = false;
        fabricTypes(problems);
        fluidListeners(UNREAD);
        canAvoidHazards = null;
        try {
            Class<?> type = Class.forName("com.corosus.mobtimizations.Mobtimizations");
            canAvoidHazards = MethodHandles.publicLookup().findStatic(type, "canAvoidHazards", MethodType.methodType(boolean.class, Mob.class));
        } catch (ClassNotFoundException e) {
        } catch (ReflectiveOperationException e) {
            UNREAD.add("unknown version of Mobtimizations");
        } catch (LinkageError e) {
            problems.add("cannot read Mobtimizations: " + e);
        }
        return problems;
    }

    private static void fabricTypes(List<String> problems) {
        try {
            for (Field field : Class.forName("net.fabricmc.fabric.api.registry.LandPathNodeTypesRegistry").getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) || !Map.class.isAssignableFrom(field.getType())) continue;
                field.setAccessible(true);
                if (!((Map<?, ?>) field.get(null)).isEmpty()) problems.add("path types registered through Fabric");
            }
        } catch (ClassNotFoundException e) {
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            problems.add("cannot read Fabric's path types: " + e);
        }
    }

    private static void fluidListeners(List<String> problems) {
        customNpcs |= Platform.get().solidFluidListeners(problems, REVIEWED_LISTENERS);
    }

    static boolean scriptsListen() throws ReflectiveOperationException {
        return customNpcs && Gates.customNpcsScriptsOn();
    }

    private static boolean declares(Class<?> type, String name) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(name)) return true;
        }
        return false;
    }

    static boolean overrides(Class<?> type, Class<?> base, String name) {
        try {
            for (Class<?> c = type; c != null && c != base; c = c.getSuperclass()) {
                if (declares(c, name)) return true;
            }
            return false;
        } catch (LinkageError e) {
            return true;
        }
    }

    static int switches(NodeEvaluator evaluator) throws IllegalAccessException {
        int all = 0;
        for (Field field : SWITCHES) {
            Object value = field.get(evaluator);
            all = 31 * all + (value instanceof Enum<?> e ? e.ordinal() + 2 : Boolean.TRUE.equals(value) ? 1 : 0);
        }
        return all;
    }

    static boolean plainMob(Mob mob) {
        return PLAIN_MOB.get(mob.getClass());
    }

    /** PathTable treats liquids as empty, so query the mob directly in case mixins alter canStandOnFluid. */
    static boolean standsOnFluid(Mob mob) {
        for (FluidState fluid : SOURCES) {
            if (mob.canStandOnFluid(fluid)) return true;
        }
        return false;
    }

    static boolean skipsNeighbours(Mob mob) throws Throwable {
        return canAvoidHazards != null && !(boolean) canAvoidHazards.invokeExact(mob);
    }
}
