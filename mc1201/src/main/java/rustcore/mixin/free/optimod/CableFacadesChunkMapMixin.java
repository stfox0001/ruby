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

/**
 * Companion to CableFacadesLevelMapMixin: backs ChunkFacadeMap.chunkMap with a ConcurrentHashMap so concurrent reads across regions
 * never race with facade updates.
 */
@Pseudo
@Mixin(targets = "com.portingdeadmods.cable_facades.data.helper.ChunkFacadeMap", remap = false)
abstract class CableFacadesChunkMapMixin {
    @Shadow @Final @Mutable private Map<?, ?> chunkMap;

    @Inject(method = {"<init>()V", "<init>(Ljava/util/Map;)V"}, at = @At("TAIL"), remap = false)
    private void rustcore$concurrentMap(CallbackInfo ci) {
        if (!(chunkMap instanceof ConcurrentHashMap)) {
            chunkMap = chunkMap == null ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(chunkMap);
        }
    }
}
