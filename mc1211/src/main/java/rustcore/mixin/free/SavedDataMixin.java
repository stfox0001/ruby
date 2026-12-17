package rustcore.mixin.free;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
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

/**
 * Part 1e: saved data is shared by the whole server, and reading it also loads and remembers it in a HashMap. What is read is then
 * changed in place: an item frame with a map, for example, updates the map's carriers and markers in the tracker of its region
 * (ServerEntity.sendChanges, then MapItemSavedData.tickCarriedBy). So a region thread that loads or writes saved data stops all other
 * regions until its unit ends, as region.SavedDataMixin holds the phase in the barrier mode.
 * <p>a read of a file that is already in the cache only holds the lane of that file until the unit
 * ends (Threads.savedDataHit): two regions still never use the same saved data object at once, but the others go on. The cache map
 * is made synchronized, so a Server thread chunk step that loads saved data never changes the map under a region's read. Other
 * threads are not held.
 * <p>Item 23: a region thread holds that lane only to the end of the entity, block entity or scheduled tick that read the file
 * (Threads.itemEnd, -Druby.free.savedDataShort).
 */
@Mixin(DimensionDataStorage.class)
abstract class SavedDataMixin {
    @Shadow @Final @Mutable private Map<SavedDataType<?>, java.util.Optional<SavedData>> cache;

    @Unique private final Map<String, Gate.Lane> rustcore$lanes = new ConcurrentHashMap<>();

    @Inject(method = "<init>", at = @At("TAIL"))
    private void rustcore$syncCache(CallbackInfo ci) {
        // Include cached misses (Optional.empty) in the synchronized view.
        cache = Collections.synchronizedMap(cache);
    }

    @Inject(method = "get", at = @At("HEAD"))
    private void rustcore$read(SavedDataType<?> type,
            CallbackInfoReturnable<SavedData> cir) {
        // NeoForge's forced-ticket trackers mutate both saved data and live distance graphs.
        if (type.equals(net.minecraft.world.level.TicketStorage.TYPE)) {
            Threads.stopAll("ticket storage");
            return;
        }
        String name = type.id();
        // Server chunk steps must still take the same lane, including cached misses.
        // The lane uses the short-hold model.
        if (Threads.SAVED_DATA_LANE && (Threads.onRegionThread()
                ? Platform.get().savedDataReadOnly(cache, type) : cache.containsKey(type))) {
            // Mod saved data backed by thread-safe maps (cable_facades, puffish_skills) skip the lane on cache hits;
            // -Druby.free.safeSavedData=false disables this bypass and relies on short-hold lanes only.
            if (Threads.savedDataFree(name)) return;
            Threads.savedDataHit(rustcore$lanes.computeIfAbsent(name, n -> new Gate.Lane(n, Threads.SAVED_DATA_SHORT)));
        } else Threads.stopAll("saved data");
    }

    @Inject(method = "set", at = @At("HEAD"))
    private void rustcore$write(CallbackInfo ci) {
        Threads.stopAll("saved data");
    }
}
