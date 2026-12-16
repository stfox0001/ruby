package rustcore.mixin.region.fabric;

import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.world.item.crafting.Ingredient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Fabric: vanilla makes the list once and has no invalidation counter (that is Forge's, region.forge.IngredientIdsMixin). */
@Mixin(Ingredient.class)
abstract class IngredientIdsMixin {
    @Shadow
    private IntList stackingIds;

    @Inject(method = "getStackingIds", at = @At("HEAD"))
    private void rustcore$ids(CallbackInfoReturnable<IntList> cir) {
        if (stackingIds == null) Phase.hold(Why.LAZY);
    }
}
