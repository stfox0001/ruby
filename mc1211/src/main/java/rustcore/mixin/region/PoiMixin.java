package rustcore.mixin.region;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.Optional;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.cells.Cells;
import rustcore.region.Phase;
import rustcore.region.Why;

/**
 * Points of interest: reading one may load it from disk, and the answers are streams which go on after the call. So until the end of the entity.
 * In cells a section that is already there is only read: the maps change only while all cells stand still (rustcore.mixin.cells).
 */
@Mixin(SectionStorage.class)
abstract class PoiMixin<R> {
    @Shadow
    @Final
    private Long2ObjectMap<Optional<R>> storage;

    @Inject(method = "get", at = @At("HEAD"))
    private void rustcore$poi(long pos, CallbackInfoReturnable<Optional<R>> cir) {
        // Free regions: other regions change the map at any time (under the LEAF lock), so a cell never reads it without the lock and a stop.
        if (Phase.cellWave && !rustcore.region.FreeCells.ON && storage.get(pos) != null) {
            Cells.quietPoi();
            return;
        }
        Phase.hold(Why.POI);
    }
}
