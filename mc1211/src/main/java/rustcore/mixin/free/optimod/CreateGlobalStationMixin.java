package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/**
 * Item 21 (Create railway network): GlobalStation mutates station state shared between region block entity ticks and train ticks.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.station.GlobalStation", remap = false)
abstract class CreateGlobalStationMixin {
    @Inject(method = {"blockEntityAdded", "reserveFor"}, at = @At("HEAD"), remap = false)
    private void rustcore$void(CallbackInfo ci) {
        Threads.createRailway();
    }
}
