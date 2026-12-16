package rustcore.mixin.region.forge;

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
 * NeoForge 1.21.1: changeDimension(DimensionTransition) (Forge 1.20.1: the ITeleporter overload, which the vanilla one called). Was in
 * rustcore.mixin.region.EntityMixin. As region.fabric.EntityDimensionMixin: the portal search and building run before this method, in
 * Entity.handlePortal (rustcore.mixin.region.EntityMixin holds there); this hook is for the other callers, and only when the entity
 * really leaves its level (moves inside the level are covered by the move hooks, Phase.move).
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
