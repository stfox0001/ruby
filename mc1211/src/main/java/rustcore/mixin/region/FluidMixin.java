package rustcore.mixin.region;

import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Reading a shape fills a map all levels share. */
@Mixin(FlowingFluid.class)
abstract class FluidMixin {
    @Inject(method = "getShape", at = @At("HEAD"))
    private void rustcore$shape(CallbackInfoReturnable<VoxelShape> cir) {
        Phase.hold(Why.LAZY);
    }
}
