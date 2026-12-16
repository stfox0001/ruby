package rustcore.mixin.region;

import net.minecraft.world.entity.ai.village.poi.PoiManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.cells.Cells;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Asking for the distance first works off all changes. In cells, when nothing is queued, it only reads. */
@Mixin(PoiManager.class)
abstract class VillageMixin {
    @Inject(method = "sectionsToVillage", at = @At("HEAD"))
    private void rustcore$village(CallbackInfoReturnable<Integer> cir) {
        if (Phase.cellWave && !Cells.villageBusy((PoiManager) (Object) this)) return;
        Phase.hold(Why.POI);
    }
}
