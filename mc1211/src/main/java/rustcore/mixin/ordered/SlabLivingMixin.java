package rustcore.mixin.ordered;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.ordered.Slab;

/**
 * Slab reads in LivingEntity: the friction block in travelInAir and the ladder below a trapdoor in onClimbable (vanilla
 * trapdoorUsableAsLadder; Forge reads it in ForgeHooks.isLivingOnLadder, which is left alone). The feet block of onClimbable is
 * Entity.getFeetBlockState (SlabEntityMixin). Only with kind SLAB. Owner: part A.
 */
@Mixin(LivingEntity.class)
public abstract class SlabLivingMixin {
    @Redirect(method = {"travelInAir", "trapdoorUsableAsLadder"}, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState rustcore$read(Level level, BlockPos pos) {
        return Slab.read((Entity) (Object) this, level, pos, "LivingEntity");
    }
}
