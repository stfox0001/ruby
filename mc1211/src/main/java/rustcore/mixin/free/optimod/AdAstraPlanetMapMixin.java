package rustcore.mixin.free.optimod;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/** Replaces Ad Astra's PlanetHandler.planetData HashMap with a ConcurrentHashMap so cache-hit
 * reads need no Gate.Lane; if this mixin does not apply, Threads.adAstraPlanetSafe stays false. */
@Pseudo
@Mixin(targets = "earth.terrarium.adastra.common.handlers.PlanetHandler", remap = false)
abstract class AdAstraPlanetMapMixin {
    @Shadow @Final @Mutable private Map<?, ?> planetData;

    @Inject(method = "<init>", at = @At("TAIL"), remap = false)
    private void rustcore$concurrentMap(CallbackInfo ci) {
        if (!(planetData instanceof ConcurrentHashMap)) {
            planetData = planetData == null ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(planetData);
        }
        Threads.adAstraPlanetSafe = true;
    }
}
