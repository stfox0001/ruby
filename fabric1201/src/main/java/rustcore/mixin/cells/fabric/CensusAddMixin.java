package rustcore.mixin.cells.fabric;

import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.cells.Census;

/** Fabric: the vanilla addEntity(entity, worldGenSpawned). Counts every entity that enters a level, new or loaded. */
@Mixin(PersistentEntitySectionManager.class)
abstract class CensusAddMixin {
    @Inject(method = "addEntity(Lnet/minecraft/world/level/entity/EntityAccess;Z)Z", at = @At("RETURN"))
    private void rustcore$census(CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) Census.added();
    }
}
