package rustcore.mixin.region;

import net.minecraft.world.ticks.LevelTicks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** One map of the next ticks for the whole level. */
@Mixin(LevelTicks.class)
abstract class TicksMixin {
    @Inject(method = "schedule", at = @At("HEAD"))
    private void rustcore$holdSchedule(CallbackInfo ci) {
        Phase.hold(Why.SCHEDULE);
    }
}
