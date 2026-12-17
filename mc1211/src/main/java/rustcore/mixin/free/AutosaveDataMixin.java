package rustcore.mixin.free;

import java.nio.file.Path;
import java.util.Optional;
import net.minecraft.nbt.CompoundTag;
import java.util.ArrayDeque;
import java.util.Map;
import net.minecraft.core.HolderLookup;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.AutosaveSpread;

/** The saved data files of the timed autosave, one per tick (AutosaveSpread). */
@Mixin(DimensionDataStorage.class)
abstract class AutosaveDataMixin implements AutosaveSpread.Data {
    @Shadow @Final private Map<String, Optional<SavedData>> cache;
    @Shadow @Final private HolderLookup.Provider registries;
    @Unique private final ArrayDeque<String> rustcore$files = new ArrayDeque<>();

    @Shadow private Path getDataFile(String name) {
        throw new AssertionError();
    }

    @Shadow private java.util.concurrent.CompletableFuture<?> pendingWriteFuture;

    // An empty new batch can return an already-completed future while a spread write is still pending.
    @Inject(method = "saveAndJoin", at = @At("RETURN"))
    private void rustcore$joinPending(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        pendingWriteFuture.join();
    }

    @Unique private Thread rustcore$single;
    @Unique private Map<Path, CompoundTag> rustcore$pending;

    // Let the game chain its IO futures. A normal save still drains all remaining dirty files.
    @Inject(method = "collectDirtyTagsToSave", at = @At("HEAD"), cancellable = true)
    private void rustcore$select(CallbackInfoReturnable<Map<Path, CompoundTag>> cir) {
        if (rustcore$single == Thread.currentThread() && rustcore$pending != null) {
            cir.setReturnValue(rustcore$pending);
            rustcore$pending = null;
        } else rustcore$files.clear();
    }

    @Override public void rustcore$queueFiles() {
        if (!rustcore$files.isEmpty()) return;
        synchronized (cache) {
            rustcore$files.addAll(cache.keySet());
        }
    }

    @Override public void rustcore$saveOne() {
        for (String name; (name = rustcore$files.poll()) != null; ) {
            SavedData data = cache.getOrDefault(name, Optional.empty()).orElse(null);
            if (data == null || !data.isDirty()) continue;
            rustcore$pending = Map.of(getDataFile(name), data.save(registries));
            rustcore$single = Thread.currentThread();
            try {
                ((DimensionDataStorage) (Object) this).scheduleSave();
            } finally {
                rustcore$pending = null;
                rustcore$single = null;
            }
            return;
        }
    }
}
