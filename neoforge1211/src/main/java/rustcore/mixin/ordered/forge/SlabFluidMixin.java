package rustcore.mixin.ordered.forge;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.ordered.Slab;

/**
 * Slab reads in NeoForge's updateFluidHeightAndDoFluidPushing() (plan 5.2): the one level().getFluidState(pos) of the cell loop. NeoForge
 * 1.21.1 dropped Forge 1.20.1's Predicate<FluidState> overload; the no-argument method computes all fluid types at once, and the vanilla
 * updateFluidHeightAndDoFluidPushing(TagKey, double) only calls it. The fluid types, the heights and the flow are computed by the original
 * code from the same FluidState instance. Only with kind SLAB. Owner: part A.
 */
@Mixin(Entity.class)
public abstract class SlabFluidMixin {
    @Redirect(method = "updateFluidHeightAndDoFluidPushing()V", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState rustcore$fluid(Level level, BlockPos pos) {
        return Slab.readFluid((Entity) (Object) this, level, pos, "updateFluidHeightAndDoFluidPushing");
    }
}
