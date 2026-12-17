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

/**
 * NeoForge only: getPartEntities is NeoForge's (dragonParts from 1.21.4 on), and every entity search (Level.getEntities) walks it. Part 1e: parts are added and removed on
 * region threads and in the Server thread's chunk part while other regions search, so a search walks a copy taken under the lock of the
 * synchronized map (rustcore.free.SafeMaps).
 */
@Mixin(ServerLevel.class)
abstract class PartsMixin {
    @SuppressWarnings("unchecked")
    @Inject(method = {"getPartEntities", "dragonParts"}, at = @At("HEAD"), cancellable = true, remap = false)
    private void rustcore$parts(CallbackInfoReturnable<Collection<PartEntity<?>>> cir) {
        if (Global.THREADS && FreeLevel.of(this) != null) cir.setReturnValue((Collection<PartEntity<?>>) SafeMaps.parts(this));
    }
}
