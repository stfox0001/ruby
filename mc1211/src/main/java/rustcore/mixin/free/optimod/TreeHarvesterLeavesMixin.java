package rustcore.mixin.free.optimod;

import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.mods.LeafWait;

/** Leaves on land that is not loaded wait for it instead of loading it (LeafWait). */
@Pseudo
@Mixin(targets = "com.natamus.treeharvester_common_forge.events.LeafEvents", remap = false)
abstract class TreeHarvesterLeavesMixin {
    @Inject(method = "onWorldTick(Lnet/minecraft/server/level/ServerLevel;)V", at = @At("HEAD"), require = 0, remap = false)
    private static void rustcore$wait(ServerLevel level, CallbackInfo ci) {
        LeafWait.tick(level);
    }
}
