package rustcore.mixin.free;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.Platform;
import rustcore.free.Gate;
import rustcore.free.Threads;

/** Guards DimensionDataStorage in free mode: synchronizes the cache map, takes a per-file
 * lane on cached reads (short-hold when enabled), and acquires STOP on loads or writes. */
@Mixin(DimensionDataStorage.class)
abstract class SavedDataMixin {
    @Shadow @Final @Mutable private Map<String, SavedData> cache;

    @Unique private final Map<String, Gate.Lane> rustcore$lanes = new ConcurrentHashMap<>();

    @Inject(method = "<init>", at = @At("TAIL"))
    private void rustcore$syncCache(CallbackInfo ci) {
        // SynchronizedMap preserves null values (vanilla caches missing files as null).
        cache = Collections.synchronizedMap(cache);
    }

    @Inject(method = "get", at = @At("HEAD"))
    private void rustcore$read(net.minecraft.world.level.saveddata.SavedData.Factory<?> factory, String name, // 1.20.2: get(Factory, String)
            CallbackInfoReturnable<SavedData> cir) {
        // Server chunk steps must still take the same lane, including null entries Forge is about to overwrite.
        // The lane uses the short-hold model.
        if (Threads.SAVED_DATA_LANE && (Threads.onRegionThread()
                ? Platform.get().savedDataReadOnly(cache, name) : cache.containsKey(name))) {
            // Known thread-safe mod saved data skips the lane on cache hits.
            if (Threads.savedDataFree(name)) return;
            Threads.savedDataHit(rustcore$lanes.computeIfAbsent(name, n -> new Gate.Lane(n, Threads.SAVED_DATA_SHORT)));
        } else Threads.stopAll("saved data");
    }

    @Inject(method = "set", at = @At("HEAD"))
    private void rustcore$write(CallbackInfo ci) {
        Threads.stopAll("saved data");
    }
}
