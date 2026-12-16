package rustcore.mixin.cells;

import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** In cells, reading POI needs no stop, so writes of the section storage stop the others. */
@Mixin(SectionStorage.class)
abstract class SectionStorageMixin {
    @Inject(method = "getOrCreate", at = @At("HEAD"))
    private void rustcore$cellsCreate(CallbackInfoReturnable<Object> cir) {
        if (Phase.cellWave) Phase.hold(Why.POI);
    }

    @Inject(method = "setDirty", at = @At("HEAD"))
    private void rustcore$cellsDirty(CallbackInfo ci) {
        if (Phase.cellWave) Phase.hold(Why.POI);
    }
}
