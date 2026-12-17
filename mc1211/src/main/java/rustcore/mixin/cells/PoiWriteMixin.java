package rustcore.mixin.cells;

import net.minecraft.world.entity.ai.village.poi.PoiManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** In cells, reading POI needs no stop, so every change of the POI maps must stop the others. Block changes stop them already. */
@Mixin(PoiManager.class)
abstract class PoiWriteMixin {
    @Inject(method = "add", at = @At("HEAD"))
    private void rustcore$cellsPoiAdd(org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<net.minecraft.world.entity.ai.village.poi.PoiRecord> cir) {
        if (Phase.cellWave) Phase.hold(Why.POI);
    }

    @Inject(method = {"remove", "ensureLoadedAndValid", "checkConsistencyWithBlocks"}, at = @At("HEAD"))
    private void rustcore$cellsPoiWrite(CallbackInfo ci) {
        if (Phase.cellWave) Phase.hold(Why.POI);
    }
}
