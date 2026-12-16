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

/**
 * Ad Astra keeps per-position oxygen, temperature and gravity in a DimensionDataStorage SavedData ("adastra_planet_data", class
 * PlanetHandler) that every living entity reads on every move (PlanetHandler.hasOxygen, getTemperature, getGravity: Map.get). Its
 * planetData map is a plain HashMap, so the saved data lane serialised all regions on it. The only other uses of the map are
 * computeIfAbsent plus a primitive field write of PlanetData (oxygen, temperature and gravity machines), loadData (put, on load under
 * the STOP) and saveData (entrySet iteration, in the save window); nothing removes entries. Backed by a ConcurrentHashMap, gets,
 * computeIfAbsent and iteration are thread-safe and a single boolean, short or float field never tears, so cache-hit reads need no
 * Gate.Lane. Reads and writes from different regions already come in no fixed order. If this mixin does not apply (another Ad Astra
 * build), Threads.adAstraPlanetSafe stays false and the lane stays as it was.
 */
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
