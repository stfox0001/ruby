package rustcore.mixin.region;

import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Reading also loads and remembers. What is read is shared, so until the end of the entity. */
@Mixin(DimensionDataStorage.class)
abstract class SavedDataMixin {
    @Inject(method = "get", at = @At("HEAD"))
    private void rustcore$read(CallbackInfoReturnable<SavedData> cir) {
        Phase.hold(Why.SAVED);
    }

    @Inject(method = "set", at = @At("HEAD"))
    private void rustcore$write(CallbackInfo ci) {
        Phase.hold(Why.SAVED);
    }
}
