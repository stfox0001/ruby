package rustcore.mixin.region.forge;

import it.unimi.dsi.fastutil.ints.IntList;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.item.crafting.Ingredient;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Forge only: the invalidation counter is Forge's. Was in rustcore.mixin.region.IngredientMixin. */
@Mixin(Ingredient.class)
abstract class IngredientIdsMixin {
    @Shadow
    private IntList stackingIds;
    @Shadow(remap = false)
    private int invalidationCounter;
    @Shadow(remap = false)
    @Final
    private static AtomicInteger INVALIDATION_COUNTER;

    /** The original shows the list before it is filled, and makes it again after a reload. */
    @Inject(method = "getStackingIds", at = @At("HEAD"))
    private void rustcore$ids(CallbackInfoReturnable<IntList> cir) {
        if (stackingIds == null || invalidationCounter != INVALIDATION_COUNTER.get()) Phase.hold(Why.LAZY);
    }
}
