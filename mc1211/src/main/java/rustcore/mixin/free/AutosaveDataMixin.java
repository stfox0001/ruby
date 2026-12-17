package rustcore.mixin.free;

import java.io.File;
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
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.AutosaveSpread;

/** The saved data files of the timed autosave, one per tick (AutosaveSpread). */
@Mixin(DimensionDataStorage.class)
abstract class AutosaveDataMixin implements AutosaveSpread.Data {
    @Shadow @Final private Map<String, SavedData> cache;
    @Shadow @Final private HolderLookup.Provider registries;
    @Unique private final ArrayDeque<String> rustcore$files = new ArrayDeque<>();

    @Shadow private File getDataFile(String name) {
        throw new AssertionError();
    }

    @Inject(method = "save", at = @At("HEAD"))
    private void rustcore$whole(CallbackInfo ci) {
        rustcore$files.clear();
    }

    @Override public void rustcore$queueFiles() {
        if (!rustcore$files.isEmpty()) return;
        synchronized (cache) {
            rustcore$files.addAll(cache.keySet());
        }
    }

    @Override public void rustcore$saveOne() {
        for (String name; (name = rustcore$files.poll()) != null; ) {
            SavedData data = cache.get(name);
            if (data == null || !data.isDirty()) continue;
            data.save(getDataFile(name), registries);
            return;
        }
    }
}
