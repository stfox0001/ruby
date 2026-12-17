package rustcore.mixin.free;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.ArrayDeque;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.AutosaveSpread;

/** The chunks of the timed autosave, a few per tick (AutosaveSpread). A chunk that unloads first is saved by its unload. */
@Mixin(ChunkMap.class)
abstract class AutosaveChunksMixin {
    @Shadow @Final ServerLevel level;
    @Shadow @Final private it.unimi.dsi.fastutil.longs.Long2LongMap nextChunkSaveTime;
    @Shadow private volatile Long2ObjectLinkedOpenHashMap<ChunkHolder> visibleChunkMap;
    @Unique private final ArrayDeque<ChunkHolder> rustcore$toSave = new ArrayDeque<>();

    @Shadow private boolean saveChunkIfNeeded(ChunkHolder holder, long now) {
        throw new AssertionError();
    }

    @Inject(method = "saveAllChunks", at = @At("HEAD"), cancellable = true)
    private void rustcore$spread(boolean flush, CallbackInfo ci) {
        if (flush || !AutosaveSpread.direct(true)) {
            rustcore$toSave.clear();
            return;
        }
        nextChunkSaveTime.clear();
        if (rustcore$toSave.isEmpty()) rustcore$toSave.addAll(visibleChunkMap.values());
        ci.cancel();
    }

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"))
    private void rustcore$some(BooleanSupplier time, CallbackInfo ci) {
        if (rustcore$toSave.isEmpty() || level.noSave || net.minecraft.SharedConstants.DEBUG_DONT_SAVE_WORLD) return;
        long now = net.minecraft.util.Util.getMillis();
        long until = System.nanoTime() + 2_000_000L;
        for (int least = rustcore$toSave.size() / 2400 + 1; !rustcore$toSave.isEmpty() && (least-- > 0 || System.nanoTime() < until); ) {
            ChunkHolder holder = rustcore$toSave.poll();
            if (visibleChunkMap.get(holder.getPos().toLong()) == holder) saveChunkIfNeeded(holder, now);
        }
    }
}
