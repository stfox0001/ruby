package rustcore.mixin.free.forge;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * EntityJoinLevelEvent listeners may move the entity after ServerLevel.addEntity checks the region.
 * Forge writes to the section here both after the event passes and when skipped, so acquire the region for its final position first.
 */
@Mixin(PersistentEntitySectionManager.class)
abstract class EntityJoinMixin {
    @Inject(method = "addEntityWithoutEvent(Lnet/minecraft/world/level/entity/EntityAccess;Z)Z", at = @At("HEAD"), remap = false)
    private void rustcore$join(EntityAccess entry, boolean loaded, CallbackInfoReturnable<Boolean> cir) {
        if (Threads.onRegionThread() && entry instanceof Entity entity) {
            Threads.touch(entity.level(), entity.getBlockX(), entity.getBlockZ());
        }
    }
}
