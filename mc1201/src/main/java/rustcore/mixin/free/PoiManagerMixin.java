package rustcore.mixin.free;

import net.minecraft.world.entity.ai.village.poi.PoiManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;
import rustcore.free.Threads;

/**
 * Part 1e: the village distance tracker of the POI manager runs its updates when asked; that happens under the LEAF lock too. setDirty and
 * onSectionLoad of PoiManager change the tracker after (or without) the SectionStorage part, so they hold LEAF over their whole body.
 *
 * <p>sectionsToVillage without queued updates only reads (runAllUpdates returns at once, then one level is read): it shares the read lock
 * then, decided at its start under that lock, so no update can be queued meanwhile. With updates queued it takes the write lock.
 */
@Mixin(PoiManager.class)
abstract class PoiManagerMixin {
    @Inject(method = "sectionsToVillage", at = @At("HEAD"))
    private void rustcore$lock(CallbackInfoReturnable<Integer> cir) {
        Threads.leafRead();
        if (Global.THREADS && !Threads.villageQuiet(this)) Threads.leafReadToWrite();
    }

    @Inject(method = "sectionsToVillage", at = @At("RETURN"))
    private void rustcore$unlock(CallbackInfoReturnable<Integer> cir) {
        Threads.leafCheckHeld();
        Threads.leafUnlock();
    }

    @Inject(method = {"tick", "setDirty", "onSectionLoad"}, at = @At("HEAD"))
    private void rustcore$lockTick(CallbackInfo ci) {
        Threads.leafLock();
    }

    @Inject(method = {"tick", "setDirty", "onSectionLoad"}, at = @At("RETURN"))
    private void rustcore$unlockTick(CallbackInfo ci) {
        Threads.leafUnlock();
    }
}
