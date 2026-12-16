package rustcore.mixin.region.forge;

import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Forge only: addEntityWithoutEvent is Forge's. Vanilla (Fabric) adds every entity through addEntity, which region.EntityManagerMixin holds. */
@Mixin(PersistentEntitySectionManager.class)
abstract class EntityManagerQuietMixin {
    /** Players and mods which skip the event. */
    @Inject(method = "addEntityWithoutEvent", at = @At("HEAD"), remap = false)
    private void rustcore$addQuietly(CallbackInfoReturnable<Boolean> cir) {
        Phase.hold(Why.ADD);
    }
}
