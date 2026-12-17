package rustcore.mixin.free.fabric;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.TeleportTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/** Stop other regions before an entity crosses dimensions. Same-level moves use the movement hooks. */
@Mixin(Entity.class)
abstract class DimensionMixin {
    @Inject(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)Lnet/minecraft/world/entity/Entity;", at = @At("HEAD"))
    private void rustcore$stopForDimension(TeleportTransition transition, CallbackInfoReturnable<Entity> cir) {
        Entity self = (Entity) (Object) this;
        // The same test vanilla makes after this point (Entity.teleport: a ServerLevel, not removed, another dimension).
        if (self.level() instanceof ServerLevel level && !self.isRemoved() && transition.newLevel() != null
            && transition.newLevel().dimension() != level.dimension()) {
            Threads.stopAll("dimension");
        }
    }
}
