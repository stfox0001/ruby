package rustcore.mixin.free.fabric;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.DimensionTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Fabric: the vanilla changeDimension. Part 1e (plan section 8, dimension change in step 1): stopAll before any original code.
 * 1.21: the portal search runs before this method, in Entity.handlePortal (rustcore.mixin.free.PortalMixin stops there). This hook is for
 * the other callers (ender pearls, mods), and only when the entity really leaves its level: changeDimension also moves entities inside
 * their own level now, which Ruby treats like any other move.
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
