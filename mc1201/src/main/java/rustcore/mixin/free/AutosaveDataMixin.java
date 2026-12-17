package rustcore.mixin.free;

import java.io.File;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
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
    @Shadow @Final private net.minecraft.core.HolderLookup.Provider registries;
    @Shadow @Final private Map<String, SavedData> cache;
    @Unique private final LinkedHashSet<String> rustcore$files = new LinkedHashSet<>();

    @Shadow private File getDataFile(String name) {
        throw new AssertionError();
    }

    @Inject(method = "save", at = @At("HEAD"), cancellable = true)
    private void rustcore$spread(CallbackInfo ci) {
        if (!AutosaveSpread.dataNow()) {
            rustcore$files.clear();
            return;
        }
        synchronized (cache) {
            rustcore$files.addAll(cache.keySet());
        }
        ci.cancel();
    }

    @Override public void rustcore$saveOne() {
        for (Iterator<String> it = rustcore$files.iterator(); it.hasNext(); ) {
            String name = it.next();
            it.remove();
            SavedData data = cache.get(name);
            if (data == null || !data.isDirty()) continue;
            data.save(getDataFile(name), registries);
            return;
        }
    }
}
