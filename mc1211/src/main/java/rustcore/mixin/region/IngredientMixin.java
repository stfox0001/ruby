package rustcore.mixin.region;

import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Direct ingredient holders build their membership index on the first lookup. */
@Mixin(HolderSet.Direct.class)
abstract class IngredientMixin {
    @Shadow private Set<Holder<?>> contentsSet;

    @Inject(method = "contains", at = @At("HEAD"))
    private void rustcore$index(CallbackInfoReturnable<Boolean> cir) {
        if (contentsSet == null) Phase.hold(Why.LAZY);
    }
}
