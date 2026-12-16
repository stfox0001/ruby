package rustcore;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.TreeSet;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.material.LavaFluid;
import net.minecraft.world.level.material.WaterFluid;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/** Decides whether the fluid rules are still the ones the settled test was derived from. */
public final class Gates {
    private static final Class<?>[] FLUID_CLASSES = {
        Fluid.class, FlowingFluid.class, FluidState.class, WaterFluid.class, WaterFluid.Source.class, WaterFluid.Flowing.class,
        LavaFluid.class, LavaFluid.Source.class, LavaFluid.Flowing.class,
    };
    /** Mixins read and found harmless for the settled test. */
    private static final Set<String> REVIEWED = Set.of(
        "rustcore.mixin.ShadowFluidMixin",
        // C7: a concurrent shape cache for getShape (LEAF lock for a foreign map); the shapes are the original ones.
        "rustcore.mixin.free.FluidShapeMixin",
        // Item 18: only routes a mod fluid's randomTick to its lane or the Server thread; the rules are the original ones.
        // The combined jar relocates this string together with the Fabric mixin.
        "rustcore.mixin.free.ModFluidRandomMixin",
        // Only canPassThrough. It picks directions, but canSpreadTo still has to agree before anything spreads.
        "com.simibubi.create.foundation.mixin.WaterWheelFluidSpreadMixin",
        "xaero.pac.common.mixin.MixinFlowingFluid",
        // Accessors.
        "com.simibubi.create.foundation.mixin.accessor.FlowingFluidAccessor",
        "blusunrize.immersiveengineering.mixin.accessors.FlowingFluidAccess",
        // Caches isEmpty.
        "me.jellysquid.mods.lithium.mixin.block.flatten_states.FluidStateMixin",
        // Bucket sound and a cached item variant.
        "net.fabricmc.fabric.mixin.transfer.FluidMixin",
        // Random ticks only.
        "toni.redirected.mixin.net.minecraft.world.level.material.LavaFluidMixin");
    /** Hears every event, but ignores them all until its Forge scripts are switched on. */
    private static final String CUSTOM_NPCS = "ASM: noppes.npcs.ForgeEventHandler@";

    private Gates() {}

    static Set<String> unknownMixins() {
        Set<String> unknown = new TreeSet<>();
        for (Class<?> type : FLUID_CLASSES) {
            Method[] methods;
            try {
                methods = type.getDeclaredMethods();
            } catch (LinkageError | RuntimeException e) {
                // A mod added a member whose signature names a class the server lacks.
                unknown.add("unreadable " + type.getSimpleName() + ": " + e);
                continue;
            }
            for (Method method : methods) {
                MixinMerged merged = method.getAnnotation(MixinMerged.class);
                // Free regions with cells: the prototype's own hook on getShape only stops the other cells; it changes no fluid rule.
                if (merged != null && rustcore.region.Hooks.CELLS_IN_FREE && merged.mixin().startsWith("rustcore.") && merged.mixin().endsWith(".mixin.region.FluidMixin")) continue;
                if (merged != null && !REVIEWED.contains(merged.mixin())) {
                    unknown.add(merged.mixin() + " in " + type.getSimpleName() + "." + method.getName());
                }
            }
        }
        return unknown;
    }

    static boolean tagsAllow() {
        return is(Fluids.WATER) && is(Fluids.FLOWING_WATER) && !is(Fluids.LAVA) && !is(Fluids.FLOWING_LAVA) && !is(Fluids.EMPTY);
    }

    @SuppressWarnings("deprecation")
    private static boolean is(Fluid fluid) {
        return fluid.is(FluidTags.WATER);
    }

    /** A skipped tick does not send CreateFluidSourceEvent, so nobody may be waiting for it. Forge: rustcore.loader.forge.ForgePlatform. */
    static boolean nobodyListens() {
        return Platform.get().nobodyListensToNewFluidSources();
    }

    public static boolean isCustomNpcs(Object listener) {
        return listener.toString().startsWith(CUSTOM_NPCS) && listener.toString().contains(" forgeEntity(");
    }

    private static Field scriptController;
    private static Field forgeScripts;
    private static Method scriptsEnabled;

    public static boolean customNpcsScriptsOn() throws ReflectiveOperationException {
        if (scriptsEnabled == null) {
            Class<?> type = Class.forName("noppes.npcs.controllers.ScriptController");
            scriptController = type.getField("Instance");
            forgeScripts = type.getField("forgeScripts");
            scriptsEnabled = forgeScripts.getType().getMethod("isEnabled");
        }
        return (boolean) scriptsEnabled.invoke(forgeScripts.get(scriptController.get(null)));
    }
}
