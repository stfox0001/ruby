package rustcore.mixin.region;

import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** One queue for the whole level. All updates come through here. */
@Mixin(CollectingNeighborUpdater.class)
abstract class NeighborMixin {
    @Inject(method = "addAndRun", at = @At("HEAD"))
    private void rustcore$neighbours(CallbackInfo ci) {
        Phase.hold(Why.NEIGHBOUR);
    }
}
