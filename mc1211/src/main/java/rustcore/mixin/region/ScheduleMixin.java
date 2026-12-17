package rustcore.mixin.region;

import net.minecraft.world.entity.ai.Brain;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Activity schedules now read shared environment attributes. */
@Mixin(Brain.class)
abstract class ScheduleMixin {
    @Inject(method = "updateActivityFromSchedule", at = @At("HEAD"))
    private void rustcore$plan(CallbackInfo ci) {
        Phase.hold(Why.LAZY);
    }
}
