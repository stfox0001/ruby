package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * K4, Carpet's profiler (/profile health, /profile entities): sections are started and ended from hooks that in free mode run on
 * region threads (tickChunk sections, guardEntityTick) and add into static fastutil maps (SECTION_STATS, ENTITY_TIMES, ENTITY_COUNT),
 * with the open token kept in a field of the level. Diagnostics, and with several threads the times have no exact meaning, so the
 * cheapest safe option: on a region pool thread a section is never started (null token) nor ended; on every other thread (the Server
 * thread: the window, and the modes where it runs the regions; the client Render thread for ClientLevel) Carpet's code runs unchanged. -Druby.free.carpetProfiler=off keeps Carpet's code everywhere.
 * Without Carpet this mixin has no target (it is @Pseudo).
 */
@Pseudo
@Mixin(targets = "carpet.utils.CarpetProfiler", remap = false)
abstract class CarpetProfilerMixin {
    @Inject(method = {"start_section", "start_entity_section", "start_block_entity_section"}, at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void rustcore$start(CallbackInfoReturnable<Object> cir) {
        if (Threads.carpetProfilerOff()) cir.setReturnValue(null);
    }

    @Inject(method = {"end_current_section", "end_current_entity_section"}, at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void rustcore$end(CallbackInfo ci) {
        if (Threads.carpetProfilerOff()) ci.cancel();
    }
}
