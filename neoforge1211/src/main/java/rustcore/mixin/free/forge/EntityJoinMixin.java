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
 * EntityJoinLevelEvent 的監聽器可能在 ServerLevel.addEntity 檢查完區域後移動實體。
 * NeoForge 1.21.1 在事件通過後和略過事件時（addNewEntityWithoutEvent）都從這裡寫入區段（私有方法），寫入前依最後位置取得區域。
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
