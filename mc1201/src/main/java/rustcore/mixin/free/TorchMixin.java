package rustcore.mixin.free;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.RegionData;

/**
 * R2: RedstoneTorchBlock.RECENT_TOGGLES is a static WeakHashMap with one ArrayList per level (get also expunges, so it writes).
 * Pool threads tick torches of different regions of one level at the same time, and the map and list are not thread-safe
 * (IndexOutOfBounds or NPE, a crash, burnouts lost). The list also mixed the regions' clocks. During a region tick, the region's own list
 * stands in for it (RegionData.toggles, moved with the land by FreeLevel.move); outside region ticks the original map is used, as in
 * the original (this mixin exists only with -Druby.regions=free).
 */
@Mixin(RedstoneTorchBlock.class)
abstract class TorchMixin {
    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;"), require = 1)
    private Object rustcore$toggles(Map<Object, Object> map, Object level) {
        List<RedstoneTorchBlock.Toggle> own = RegionData.toggles(level);
        return own != null ? own : map.get(level);
    }

    @Redirect(method = "isToggledTooFrequently",
        at = @At(value = "INVOKE", target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;"),
        require = 1)
    private static Object rustcore$togglesOrNew(Map<Object, Object> map, Object level, Function<Object, Object> make) {
        List<RedstoneTorchBlock.Toggle> own = RegionData.toggles(level);
        return own != null ? own : map.computeIfAbsent(level, make);
    }

    /** The prune in tick measures age on the region's tick clock, like the toggles in its list (RegionData.toggleTime). */
    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;getGameTime()J"), require = 1)
    private long rustcore$pruneTime(ServerLevel level) {
        return RegionData.toggleTime(level);
    }

    /** A new toggle is stamped on the region's tick clock (RegionData.toggleTime). */
    @Redirect(method = "isToggledTooFrequently", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getGameTime()J"), require = 1)
    private static long rustcore$stampTime(Level level) {
        return RegionData.toggleTime(level);
    }
}
