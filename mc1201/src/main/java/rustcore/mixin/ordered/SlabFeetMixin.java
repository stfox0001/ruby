package rustcore.mixin.ordered;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.ordered.Slab;

/**
 * The slab read of the feet block in Entity.getFeetBlockState (plan 5.2). Only with kind SLAB. A class of its own, so that
 * OrderedPlugin can leave it out where another mod injects at the same call (Lithium, Radium and Canary unpushable_cramming
 * put an INVOKE_ASSIGN on it) while the other slab reads stay.
 */
@Mixin(Entity.class)
public abstract class SlabFeetMixin {
    @Redirect(method = "getFeetBlockState", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState rustcore$feet(Level level, BlockPos pos) {
        return Slab.read((Entity) (Object) this, level, pos, "getFeetBlockState");
    }
}
