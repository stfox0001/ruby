package rustcore.mixin.region.fabric;

import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Fabric: the vanilla changeDimension. Forge has its own with an ITeleporter (region.forge.EntityDimensionMixin). */
@Mixin(Entity.class)
abstract class EntityDimensionMixin {
    /** Touches two levels, loads chunks and may build a portal. */
    @Inject(method = "changeDimension(Lnet/minecraft/server/level/ServerLevel;)Lnet/minecraft/world/entity/Entity;", at = @At("HEAD"))
    private void rustcore$changeDimension(CallbackInfoReturnable<Entity> cir) {
        Phase.holdAll(Why.DIMENSION);
    }
}
