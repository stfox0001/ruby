package rustcore.mixin.cells.forge;

import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.cells.Census;

/** Forge (addEntityWithoutEvent is Forge's). Counts every entity that enters a level, new or loaded. */
@Mixin(PersistentEntitySectionManager.class)
abstract class CensusAddMixin {
    @Inject(method = "addEntityWithoutEvent", at = @At("RETURN"), remap = false)
    private void rustcore$census(CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) Census.added();
    }
}
