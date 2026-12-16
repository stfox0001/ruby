package rustcore.mixin.region;

import net.minecraft.world.level.storage.loot.LootContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Loot draws from random sequences of the whole server, after this call. So until the end of the entity. */
@Mixin(LootContext.Builder.class)
abstract class LootMixin {
    @Inject(method = "create", at = @At("HEAD"))
    private void rustcore$loot(CallbackInfoReturnable<LootContext> cir) {
        Phase.hold(Why.LOOT);
    }
}
