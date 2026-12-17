package rustcore.mixin.free.forge;

import java.util.Collection;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.entity.PartEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.FreeLevel;
import rustcore.free.Global;
import rustcore.free.SafeMaps;

/** NeoForge widens dragonParts to all multipart entities. */
@Mixin(ServerLevel.class)
abstract class PartsMixin {
    @SuppressWarnings("unchecked")
    @Inject(method = "dragonParts()Ljava/util/Collection;", at = @At("HEAD"), cancellable = true, remap = false)
    private void rustcore$parts(CallbackInfoReturnable<Collection<PartEntity<?>>> cir) {
        if (Global.THREADS && FreeLevel.of(this) != null) cir.setReturnValue((Collection<PartEntity<?>>) SafeMaps.parts(this));
    }
}
