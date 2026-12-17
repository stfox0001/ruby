package rustcore.mixin.free;

import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.TickingRangeSnap;

/** Part 1e: tells FreeLevel.publishTickingRange that a vanilla ticking level may have changed (see TickingRangeSnap.Version). */
@Mixin(SimulationChunkTracker.class)
abstract class TickingVersionMixin {
    @Inject(method = "setLevel(JI)V", at = @At("HEAD"), require = 1)
    private void rustcore$changed(long pos, int level, CallbackInfo ci) {
        TickingRangeSnap.Version.bump();
    }
}
