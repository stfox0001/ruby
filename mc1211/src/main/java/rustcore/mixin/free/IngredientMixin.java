package rustcore.mixin.free;

import net.minecraft.core.HolderSet;
import org.spongepowered.asm.mixin.Mixin;

/** Plugin publishes the lazily built, immutable membership set with a volatile store. */
@Mixin(HolderSet.Direct.class)
abstract class IngredientMixin {}
