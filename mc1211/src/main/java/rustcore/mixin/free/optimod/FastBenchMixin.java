package rustcore.mixin.free.optimod;

import java.util.Map;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Optimisation plan item 6, FastWorkbench 8.0.4 (element, survival5, decbench): SlotUpdateManager.queueSlotUpdate puts the grid update
 * of a crafting table into a static IdentityHashMap; players of several regions craft at once, so the put takes the map's lock. The
 * map is walked and cleared by its ServerTickEvent END handler, which runs in the window (all regions stopped), as before. Without
 * the mod this mixin has no target (it is @Pseudo).
 */
@Pseudo
@Mixin(targets = "dev.shadowsoffire.fastbench.util.SlotUpdateManager", remap = false)
abstract class FastBenchMixin {
    @Redirect(method = "queueSlotUpdate", remap = false,
        at = @At(value = "INVOKE", target = "Ljava/util/Map;putIfAbsent(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", remap = false))
    private static Object rustcore$queue(Map<Object, Object> updates, Object grid, Object update) {
        synchronized (updates) {
            return updates.putIfAbsent(grid, update);
        }
    }
}
