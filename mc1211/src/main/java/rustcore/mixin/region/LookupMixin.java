package rustcore.mixin.region;

import net.minecraft.world.level.entity.EntityLookup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** A walk over all entities of the level. */
@Mixin(EntityLookup.class)
abstract class LookupMixin {
    @Inject(method = "getEntities", at = @At("HEAD"))
    private void rustcore$everyone(CallbackInfo ci) {
        Phase.holdAll(Why.EVERYONE);
    }
}
