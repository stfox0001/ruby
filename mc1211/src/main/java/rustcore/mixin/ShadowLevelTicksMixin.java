package rustcore.mixin;

import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.SettledFluids;

@Mixin(LevelTicks.class)
abstract class ShadowLevelTicksMixin {
    @Inject(method = "schedule", at = @At("HEAD"))
    private void rustcore$schedule(ScheduledTick<?> tick, CallbackInfo ci) {
        SettledFluids.changed();
    }
}
