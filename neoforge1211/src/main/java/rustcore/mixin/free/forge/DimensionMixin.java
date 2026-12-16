package rustcore.mixin.free.forge;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.DimensionTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * NeoForge 1.21.1. Part 1e (plan section 8, dimension change in step 1): stopAll before any original code, before NeoForge's
 * onTravelToDimension too (as in Forge 1.20.1, whose hook was the ITeleporter overload; 1.21 has only changeDimension(DimensionTransition)).
 * Same as free.fabric.DimensionMixin: the portal search runs before this method, in Entity.handlePortal (rustcore.mixin.free.PortalMixin
 * stops there); this hook is for the other callers, and only when the entity really leaves its level, as changeDimension also moves
 * entities inside their own level now.
 */
@Mixin(Entity.class)
abstract class DimensionMixin {
    @Inject(method = "changeDimension(Lnet/minecraft/world/level/portal/DimensionTransition;)Lnet/minecraft/world/entity/Entity;", at = @At("HEAD"))
    private void rustcore$stopForDimension(DimensionTransition transition, CallbackInfoReturnable<Entity> cir) {
        Entity self = (Entity) (Object) this;
        // The same test vanilla makes after this point (Entity.changeDimension: a ServerLevel, not removed, another dimension).
        if (self.level() instanceof ServerLevel level && !self.isRemoved() && transition.newLevel() != null
            && transition.newLevel().dimension() != level.dimension()) {
            Threads.stopAll("dimension");
        }
    }
}
