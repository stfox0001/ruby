package rustcore.mixin.region.forge;

import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Forge only: Forge's changeDimension takes an ITeleporter, and the vanilla one calls it. Was in rustcore.mixin.region.EntityMixin. */
@Mixin(Entity.class)
abstract class EntityDimensionMixin {
    /** Touches two levels, loads chunks and may build a portal. */
    @Inject(method = "changeDimension(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraftforge/common/util/ITeleporter;)Lnet/minecraft/world/entity/Entity;", at = @At("HEAD"), remap = false)
    private void rustcore$changeDimension(CallbackInfoReturnable<Entity> cir) {
        Phase.holdAll(Why.DIMENSION);
    }
}
