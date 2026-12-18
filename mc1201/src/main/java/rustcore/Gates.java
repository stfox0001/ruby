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
    /** Mixins reviewed as harmless to settled-fluid rules. */
    private static final Set<String> REVIEWED = Set.of(
        "rustcore.mixin.ShadowFluidMixin",
        "rustcore.mixin.free.FluidShapeMixin",
        "rustcore.mixin.free.ModFluidRandomMixin",
        "com.simibubi.create.foundation.mixin.WaterWheelFluidSpreadMixin",
        "xaero.pac.common.mixin.MixinFlowingFluid",
        "com.simibubi.create.foundation.mixin.accessor.FlowingFluidAccessor",
        "blusunrize.immersiveengineering.mixin.accessors.FlowingFluidAccess",
        "me.jellysquid.mods.lithium.mixin.block.flatten_states.FluidStateMixin",
        "net.fabricmc.fabric.mixin.transfer.FluidMixin",
        "toni.redirected.mixin.net.minecraft.world.level.material.LavaFluidMixin");
    private static final String CUSTOM_NPCS = "ASM: noppes.npcs.ForgeEventHandler@";

    private Gates() {}

    /** Returns unreviewed mixins present on fluid classes that could alter fluid behavior. */
    static Set<String> unknownMixins() {
        Set<String> unknown = new TreeSet<>();
        for (Class<?> type : FLUID_CLASSES) {
            Method[] methods;
            try {
                methods = type.getDeclaredMethods();
            } catch (LinkageError | RuntimeException e) {
                unknown.add("unreadable " + type.getSimpleName() + ": " + e);
                continue;
            }
            for (Method method : methods) {
                MixinMerged merged = method.getAnnotation(MixinMerged.class);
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

    /** Skipped fluid ticks do not fire CreateFluidSourceEvent, so no listener may be waiting on it. */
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
