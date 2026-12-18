package rustcore.mixin.free;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;
import rustcore.free.Threads;

/**
 * Lithium-family ai.poi: its column index readers read data that other region threads change under the POI LEAF lock, so they hold
 * that lock too and return their results as a list in the same order. They share the read lock when the column is already in the
 * index and take the write lock otherwise. Priority 1500: applied after the mods' mixins add the methods, whose names differ per version.
 */
@Mixin(value = SectionStorage.class, priority = 1500)
abstract class PoiColumnsMixin {
    @Inject(method = {"getWithinChunkColumn", "getInChunkColumn", "lithium$getWithinChunkColumn", "lithium$getInChunkColumn"}, at = @At("HEAD"), require = 0, remap = false)
    private void rustcore$lockColumn(int x, int z, CallbackInfoReturnable<Object> cir) {
        Threads.leafRead();
        if (Global.THREADS && !Threads.columnLoaded(this, x, z)) Threads.leafReadToWrite();
    }

    @Inject(method = {"getWithinChunkColumn", "lithium$getWithinChunkColumn"}, at = @At("RETURN"), cancellable = true, require = 0, remap = false)
    private void rustcore$unlockWithin(int x, int z, CallbackInfoReturnable<Stream<Object>> cir) {
        try {
            Stream<Object> lazy = cir.getReturnValue();
            if (lazy != null && Threads.leafHeldAny()) {
                List<Object> now = new ArrayList<>();
                lazy.forEachOrdered(now::add);
                cir.setReturnValue(now.stream());
            }
        } finally {
            Threads.leafUnlock();
        }
    }

    @Inject(method = {"getInChunkColumn", "lithium$getInChunkColumn"}, at = @At("RETURN"), cancellable = true, require = 0, remap = false)
    private void rustcore$unlockIn(int x, int z, CallbackInfoReturnable<Iterable<Object>> cir) {
        try {
            Iterable<Object> lazy = cir.getReturnValue();
            if (lazy != null && Threads.leafHeldAny()) {
                List<Object> now = new ArrayList<>();
                for (Object o : lazy) now.add(o);
                cir.setReturnValue(now);
            }
        } finally {
            Threads.leafUnlock();
        }
    }

    /** Lithium 0.21 replaced getWithinChunkColumn by this reader; it returns a finished result, so only the lock is needed. */
    @Inject(method = "lithium$getFirstInRangeInChunkColumn", at = @At("HEAD"), require = 0, remap = false)
    private void rustcore$lockFirst(CallbackInfoReturnable<Object> cir, @Local(ordinal = 0, argsOnly = true) int x,
            @Local(ordinal = 1, argsOnly = true) int z) {
        Threads.leafRead();
        if (Global.THREADS && !Threads.columnLoaded(this, x, z)) Threads.leafReadToWrite();
    }

    @Inject(method = "lithium$getFirstInRangeInChunkColumn", at = @At("RETURN"), require = 0, remap = false)
    private void rustcore$unlockFirst(CallbackInfoReturnable<Object> cir) {
        Threads.leafUnlock();
    }
}
