package rustcore.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import rustcore.RustDensity;

/** Narrow the game's search without evaluating its dynamic upper bound twice. */
@Mixin(DensityFunctions.FindTopSurface.class)
abstract class SurfaceSearchMixin {
    @Shadow @Final private DensityFunction density;
    @Shadow @Final private int lowerBound;
    @Shadow @Final private int cellHeight;

    @ModifyExpressionValue(method = "compute", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Mth;floor(D)I"), require = 1)
    private int rustcore$firstCell(int cell, DensityFunction.FunctionContext at, @Share("surface") LocalRef<Integer> check) {
        if (!(density instanceof RustDensity rust)) return cell;
        int top = cell * cellHeight;
        if (top <= lowerBound) return cell;
        int y = rust.highest(at.blockX(), at.blockZ(), top, lowerBound, cellHeight, 0.0);
        if (y == Integer.MIN_VALUE) return cell;
        if (y == Integer.MAX_VALUE) y = lowerBound;
        if (rust.quick()) return Math.floorDiv(y, cellHeight);
        check.set(y);
        return cell;
    }

    // Not an @Inject: its return-value slot would overwrite the shared local of the first handler.
    @ModifyReturnValue(method = "compute", at = @At("RETURN"), require = 1)
    private double rustcore$compareSurface(double found, DensityFunction.FunctionContext at, @Share("surface") LocalRef<Integer> check) {
        Integer predicted = check.get();
        if (predicted != null && density instanceof RustDensity rust) rust.compare(predicted, (int) found, at.blockX(), at.blockZ());
        return found;
    }
}
