package rustcore.mixin.free;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.Optional;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;
import rustcore.free.Threads;

/**
 * Part 1e (plan section 6, POI): the section map and the dirty set of the POI storage get the LEAF lock; inside it nothing waits for a
 * region or the Server thread (only for the IO worker when a column is read). readColumn is locked too: Lithium's getNonEmptyPOISections
 * calls it without getOrLoad (T9). An exception inside leaves the lock to the end of the unit.
 *
 * <p>get only reads the map, and getOrLoad only reads it when the section is there already (otherwise it reads the column, a change):
 * both take the shared read lock then, decided at their start under that lock. getOrCreate, tick, setDirty, flush and readColumn take the
 * write lock, which excludes every reader and writer as before.
 */
@Mixin(SectionStorage.class)
abstract class PoiLeafMixin<R> {
    @Shadow
    @Final
    private Long2ObjectMap<Optional<R>> storage;

    @Inject(method = "get", at = @At("HEAD"))
    private void rustcore$lockGet(long key, CallbackInfoReturnable<Object> cir) {
        Threads.leafRead();
    }

    @Inject(method = "getOrLoad", at = @At("HEAD"))
    private void rustcore$lockLoad(long key, CallbackInfoReturnable<Object> cir) {
        Threads.leafRead();
        // A missing section makes getOrLoad read its column (readColumn changes the maps): the write lock before the body starts.
        if (Global.THREADS && storage.get(key) == null) Threads.leafReadToWrite();
    }

    @Inject(method = "getOrCreate", at = @At("HEAD"))
    private void rustcore$lockCreate(long key, CallbackInfoReturnable<Object> cir) {
        Threads.leafLock();
    }

    @Inject(method = {"get", "getOrLoad", "getOrCreate"}, at = @At("RETURN"))
    private void rustcore$unlockRead(long key, CallbackInfoReturnable<Object> cir) {
        Threads.leafUnlock();
    }

    @Inject(method = {"tick", "setDirty", "flush", "readColumn(Lnet/minecraft/world/level/ChunkPos;)V", "readColumn(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/resources/RegistryOps;Lnet/minecraft/nbt/CompoundTag;)V"}, at = @At("HEAD"))
    private void rustcore$lock(CallbackInfo ci) {
        Threads.leafLock();
    }

    @Inject(method = {"tick", "setDirty", "flush", "readColumn(Lnet/minecraft/world/level/ChunkPos;)V", "readColumn(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/resources/RegistryOps;Lnet/minecraft/nbt/CompoundTag;)V"}, at = @At("RETURN"))
    private void rustcore$unlock(CallbackInfo ci) {
        Threads.leafUnlock();
    }
}
