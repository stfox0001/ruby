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
 * T9b: Lithium-family ai.poi (SerializingRegionBasedStorageMixin) adds a column index (`columns`, BitSets per chunk column) to the POI
 * section storage and two readers, getWithinChunkColumn and getInChunkColumn, which read that index and the section map directly.
 * The index is written from the section map's listener, inside readColumn / getOrCreate, which hold the POI LEAF lock
 * (PoiLeafMixin); the readers did not, so a region thread reading while another loaded a column corrupted the read
 * (ArrayIndexOutOfBoundsException in getNonEmptySections, S1 OR2). Both readers now hold the LEAF lock; their results are collected
 * inside the lock and returned as a list in the same order (getInChunkColumn's lazy Iterable, getWithinChunkColumn's Stream). The lock
 * does nothing outside free mode (Threads.leafLock), and the methods only exist with one of the mods. Priority 1500: applied after the
 * mods' mixins add them. For 1.21.1 Lithium (Fabric and NeoForge 0.15.x) and Radium 0.13.x name them lithium$getWithinChunkColumn and
 * lithium$getInChunkColumn (same column index `columns`, same readers); the old names stay for older forks.
 *
 * <p>With the column in the index the readers only read (getNonEmptyPOISections reads a missing column with readColumn, a change): they
 * share the read lock then, decided at their start under that lock; otherwise they take the write lock.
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
