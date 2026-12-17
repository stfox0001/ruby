package rustcore.mixin.free;

import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Regions share ingredients: what tempts an animal, every recipe. Forge clears the item list after a reload, and with two regions asking
 * the first could return the null of the second. getStackingIds shows its list before it is filled, so Plugin makes it synchronized.
 */
@Mixin(Ingredient.class)
abstract class IngredientMixin {
    @Shadow public abstract ItemStack[] getItems();

    @Inject(method = "getItems", at = @At("RETURN"), cancellable = true)
    private void rustcore$neverNull(CallbackInfoReturnable<ItemStack[]> cir) {
        if (cir.getReturnValue() == null) cir.setReturnValue(getItems());
    }
}
