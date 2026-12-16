package rustcore.mixin.region.forge;

import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.world.item.crafting.Ingredient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/**
 * NeoForge 1.21.1: getStackingIds is vanilla's again (it makes the list once); Forge 1.20.1's invalidation counter (invalidationCounter,
 * INVALIDATION_COUNTER) is gone. So the same test as region.fabric.IngredientIdsMixin. Was in rustcore.mixin.region.IngredientMixin.
 */
@Mixin(Ingredient.class)
abstract class IngredientIdsMixin {
    @Shadow
    private IntList stackingIds;

    /** The original shows the list before it is filled. */
    @Inject(method = "getStackingIds", at = @At("HEAD"))
    private void rustcore$ids(CallbackInfoReturnable<IntList> cir) {
        if (stackingIds == null) Phase.hold(Why.LAZY);
    }
}
