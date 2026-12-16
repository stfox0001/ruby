package rustcore.mixin.region;

import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.entity.schedule.Schedule;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** All villagers share their day plans, and a plan remembers where the last reader was. */
@Mixin(Schedule.class)
abstract class ScheduleMixin {
    @Inject(method = "getActivityAt", at = @At("HEAD"))
    private void rustcore$plan(CallbackInfoReturnable<Activity> cir) {
        Phase.hold(Why.LAZY);
    }
}
