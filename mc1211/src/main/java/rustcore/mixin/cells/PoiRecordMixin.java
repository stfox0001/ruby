package rustcore.mixin.cells;

import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** In cells, reading POI needs no stop, so every change of a record must stop the others. */
@Mixin(PoiRecord.class)
abstract class PoiRecordMixin {
    @Inject(method = {"acquireTicket", "releaseTicket"}, at = @At("HEAD"))
    private void rustcore$cellsTicket(CallbackInfoReturnable<Boolean> cir) {
        if (Phase.cellWave) Phase.hold(Why.POI);
    }
}
