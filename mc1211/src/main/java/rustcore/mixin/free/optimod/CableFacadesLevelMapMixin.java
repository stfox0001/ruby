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
 * Cable Facades stores per-chunk facade maps in a DimensionDataStorage SavedData ("cable_facades_saved_data") that is queried from
 * BlockStateBase hooks millions of times per 10 s across all regions. Backing LevelFacadeMap.chunkFacadeMaps (and ChunkFacadeMap.chunkMap)
 * with ConcurrentHashMap makes cache-hit reads safe without holding a per-dimension Gate.Lane for the whole unit.
 */
@Pseudo
@Mixin(targets = "com.portingdeadmods.cable_facades.data.helper.LevelFacadeMap", remap = false)
abstract class CableFacadesLevelMapMixin {
    @Shadow @Final @Mutable private Map<?, ?> chunkFacadeMaps;

    @Inject(method = {"<init>()V", "<init>(Ljava/util/Map;)V"}, at = @At("TAIL"), remap = false)
    private void rustcore$concurrentMap(CallbackInfo ci) {
        if (!(chunkFacadeMaps instanceof ConcurrentHashMap)) {
            chunkFacadeMaps = chunkFacadeMaps == null ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(chunkFacadeMaps);
        }
        Threads.cableFacadesLevelMapSafe = true;
    }
}
