package rustcore.mixin.cells;

import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.cells.Census;

/** Counts every entity that leaves a level, by reason. */
@Mixin(Entity.class)
abstract class CensusRemoveMixin {
    @Shadow
    public abstract boolean isRemoved();

    @Shadow
    private net.minecraft.world.level.entity.EntityInLevelCallback levelCallback;

    @Shadow
    public abstract net.minecraft.world.level.Level level();

    @Inject(method = "setRemoved", at = @At("HEAD"))
    private void rustcore$census(Entity.RemovalReason reason, CallbackInfo ci) {
        if (!isRemoved() && levelCallback != net.minecraft.world.level.entity.EntityInLevelCallback.NULL && !level().isClientSide()) Census.removed(reason);
    }
}
