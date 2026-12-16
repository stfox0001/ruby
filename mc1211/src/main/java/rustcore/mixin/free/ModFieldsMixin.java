package rustcore.mixin.free;

import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.border.WorldBorder;
import org.spongepowered.asm.mixin.Mixin;

/** Also run the post-merge field and handler adapter on shared holders without other free hooks. */
@Mixin({RecipeManager.class, WorldBorder.class})
abstract class ModFieldsMixin {}
