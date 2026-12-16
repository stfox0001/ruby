package rustcore.mixin.free;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.RegionThread;
import rustcore.free.Threads;

/**
 * Level.getChunk(x, z) on a region thread, the way to nearly every block read of a mob: a loaded chunk is answered here, from the same
 * holder cache as RegionChunkMixin uses, before ServerChunkCache.getChunk and what other mods wrap around it (C2ME takes and gives back
 * a lock there on every call to note what the thread is doing, for its crash reports). A chunk that is not there goes the normal way.
 * Priority above 1000: Lithium (world.chunk_access) overwrites this method.
 */
@Mixin(value = Level.class, priority = 1100)
abstract class LevelChunkReadMixin {
    @Inject(method = "getChunk(II)Lnet/minecraft/world/level/chunk/LevelChunk;", at = @At("HEAD"), cancellable = true)
    private void rustcore$loadedChunk(int x, int z, CallbackInfoReturnable<LevelChunk> cir) {
        if (!(Thread.currentThread() instanceof RegionThread) || !((Object) this instanceof ServerLevel level)) return;
        LevelChunk chunk = Threads.loaded(level.getChunkSource(), x, z);
        if (chunk != null) cir.setReturnValue(chunk);
    }
}
