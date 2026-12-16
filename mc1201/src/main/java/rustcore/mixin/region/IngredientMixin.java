package rustcore.mixin.region;

import it.unimi.dsi.fastutil.ints.IntList;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** All animals of a kind share what tempts them, and sheep share the dye recipes. The lists are made when the first one asks. getStackingIds: region.forge / region.fabric IngredientIdsMixin. */
@Mixin(Ingredient.class)
abstract class IngredientMixin {
    @Shadow
    private ItemStack[] itemStacks;

    @Inject(method = "getItems", at = @At("HEAD"))
    private void rustcore$items(CallbackInfoReturnable<ItemStack[]> cir) {
        if (itemStacks == null) Phase.hold(Why.LAZY);
    }
}
