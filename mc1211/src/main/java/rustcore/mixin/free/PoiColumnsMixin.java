package rustcore.mixin.free;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;
import rustcore.free.Threads;

/**
 * Guards Lithium-family POI column readers with the LEAF lock (read lock when the column is already loaded,
 * upgraded to write lock otherwise) and materializes their lazy results before unlocking.
 * Priority 1500 ensures application after Lithium-family mixins add these methods.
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
}
