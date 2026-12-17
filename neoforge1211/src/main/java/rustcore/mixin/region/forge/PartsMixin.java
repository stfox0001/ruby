package rustcore.mixin.region.forge;

import java.util.ArrayList;
import java.util.Collection;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.entity.PartEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;

/** NeoForge only: getPartEntities is NeoForge's (dragonParts from 1.21.4 on). Was in rustcore.mixin.region.ServerLevelMixin. */
@Mixin(ServerLevel.class)
abstract class PartsMixin {
    /** Every search walks the parts of all big mobs of the level. */
    @Inject(method = {"getPartEntities", "dragonParts"}, at = @At("RETURN"), cancellable = true, remap = false)
    private void rustcore$parts(CallbackInfoReturnable<Collection<PartEntity<?>>> cir) {
        if (Phase.worker() && !cir.getReturnValue().isEmpty()) cir.setReturnValue(new ArrayList<>(cir.getReturnValue()));
    }
}
