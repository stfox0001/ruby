package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * C2ME2 (C2ME fixes-worldgen-threading-issues, alpha.11.18): Level.random is C2ME's CheckedThreadLocalRandom, which throws (or with
 * enforceSafeWorldRandomAccess off, silently draws other numbers) unless the drawing thread is Level.thread. With one region in free
 * mode that region draws the level's own sequence on its region thread, as the only user (RegionRandom). isSafe answers true for that
 * source on that thread during the unit; every other access keeps C2ME's check. Without C2ME this mixin has no target (@Pseudo).
 */
@Pseudo
@Mixin(targets = "com.ishland.c2me.fixes.worldgen.threading_issues.common.CheckedThreadLocalRandom", remap = false)
abstract class C2meRandomMixin {
    @Inject(method = "isSafe", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void rustcore$lent(CallbackInfoReturnable<Boolean> cir) {
        if (Threads.borrowsRandom(this)) cir.setReturnValue(true);
    }
}
