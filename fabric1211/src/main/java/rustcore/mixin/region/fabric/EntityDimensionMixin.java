package rustcore.mixin.region.fabric;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.DimensionTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/**
 * Fabric: the vanilla changeDimension. Forge has its own (region.forge.EntityDimensionMixin).
 * 1.21: the portal search and portal building run before this method, in Entity.handlePortal (rustcore.mixin.region.EntityMixin holds
 * there). This hook is for the other callers (ender pearls, mods), and only when the entity really leaves its level: changeDimension also
 * moves entities inside their own level now, which the move hooks cover (Phase.move).
 */
@Mixin(Entity.class)
abstract class EntityDimensionMixin {
    /** Touches two levels. */
    @Inject(method = "changeDimension(Lnet/minecraft/world/level/portal/DimensionTransition;)Lnet/minecraft/world/entity/Entity;", at = @At("HEAD"))
    private void rustcore$changeDimension(DimensionTransition transition, CallbackInfoReturnable<Entity> cir) {
        Entity self = (Entity) (Object) this;
        // The same test vanilla makes after this point (Entity.changeDimension: a ServerLevel, not removed, another dimension).
        if (self.level() instanceof ServerLevel level && !self.isRemoved() && transition.newLevel() != null
            && transition.newLevel().dimension() != level.dimension()) {
            Phase.holdAll(Why.DIMENSION);
        }
    }
}
