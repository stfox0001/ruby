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

/** Guards SectionStorage maps with the LEAF read/write lock (no region or server-thread waits inside).
 * get and cache-hit getOrLoad take the shared read lock; mutators and readColumn take the write lock. */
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
        // Upgrade to write lock before reading a missing column from disk.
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
