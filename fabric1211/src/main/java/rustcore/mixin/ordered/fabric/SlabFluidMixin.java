package rustcore.mixin.ordered.fabric;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.ordered.Slab;

/**
 * Slab reads in vanilla updateFluidHeightAndDoFluidPushing(TagKey, double) (plan 5.2): the one level.getFluidState(pos) of the cell
 * loop; the tag test, heights and flow use the same FluidState instance. Only with kind SLAB. Owner: part A.
 */
@Mixin(Entity.class)
public abstract class SlabFluidMixin {
    @Redirect(method = "updateFluidHeightAndDoFluidPushing", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState rustcore$fluid(Level level, BlockPos pos) {
        return Slab.readFluid((Entity) (Object) this, level, pos, "updateFluidHeightAndDoFluidPushing");
    }
}
