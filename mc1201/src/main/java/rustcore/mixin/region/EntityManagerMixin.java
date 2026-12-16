package rustcore.mixin.region;

import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Region;
import rustcore.region.Why;

/** A new entity goes into many lists of the level at once. */
@Mixin(PersistentEntitySectionManager.class)
abstract class EntityManagerMixin<T extends EntityAccess> {
    @Shadow
    private boolean addEntity(T entity, boolean loaded) {
        throw new AssertionError();
    }

    @Inject(method = "addEntity", at = @At("HEAD"), cancellable = true)
    private void rustcore$add(T entity, boolean loaded, CallbackInfoReturnable<Boolean> cir) {
        Region r = Phase.stop(Why.ADD);
        if (r == null) return;
        try {
            cir.setReturnValue(addEntity(entity, loaded));
        } finally {
            r.leave();
        }
    }
}
