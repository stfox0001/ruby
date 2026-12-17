package rustcore.mixin.region.fabric;

import java.util.Collection;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;

/** Vanilla searches now iterate all dragon parts after the section walk. */
@Mixin(ServerLevel.class)
abstract class PartsMixin {
    @Inject(method = "dragonParts()Ljava/util/Collection;", at = @At("RETURN"), cancellable = true)
    private void rustcore$parts(CallbackInfoReturnable<Collection<EnderDragonPart>> cir) {
        if (Phase.worker() && !cir.getReturnValue().isEmpty())
            cir.setReturnValue(new java.util.ArrayList<>(cir.getReturnValue()));
    }
}
