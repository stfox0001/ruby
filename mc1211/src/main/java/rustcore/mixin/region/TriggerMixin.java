package rustcore.mixin.region;

import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** One object for all players, and an advancement that is done changes its lists. */
@Mixin(SimpleCriterionTrigger.class)
abstract class TriggerMixin {
    @Inject(method = "trigger", at = @At("HEAD"))
    private void rustcore$trigger(CallbackInfo ci) {
        Phase.hold(Why.ADVANCEMENT);
    }
}
