package rustcore.mixin.free;

import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Optimod;

/**
 * Optimisation plan item 5: after the constructor hooks of rustcore (ServerLevelMixin, priority 1000) and of Canary / Radium /
 * Lithium (default priority 1000) the level's navigation sets are made safe for region threads. A higher priority is applied later,
 * so this TAIL hook runs after theirs.
 */
@Mixin(value = ServerLevel.class, priority = 2000)
abstract class NavigationsMixin {
    @Inject(method = "<init>", at = @At("TAIL"))
    private void rustcore$navigations(CallbackInfo ci) {
        Optimod.levelMade((ServerLevel) (Object) this);
    }
}
