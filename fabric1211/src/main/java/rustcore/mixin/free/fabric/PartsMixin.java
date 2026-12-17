package rustcore.mixin.free.fabric;

import java.util.Collection;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.FreeLevel;
import rustcore.free.Global;
import rustcore.free.SafeMaps;

/** Vanilla searches now iterate all dragon parts after the section walk. */
@Mixin(ServerLevel.class)
abstract class PartsMixin {
    @SuppressWarnings("unchecked")
    @Inject(method = "dragonParts()Ljava/util/Collection;", at = @At("HEAD"), cancellable = true)
    private void rustcore$parts(CallbackInfoReturnable<Collection<EnderDragonPart>> cir) {
        if (Global.THREADS && FreeLevel.of(this) != null)
            cir.setReturnValue((Collection<EnderDragonPart>) SafeMaps.parts(this));
    }
}
