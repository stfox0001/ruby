package rustcore.mixin.free;

import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/** C2ME1 (Threads.armSameThreadOnce): around ServerChunkCache's calls of ChunkMap.addEntity / removeEntity on a region thread. */
@Mixin(ServerChunkCache.class)
abstract class C2meEntityMixin {
    @Inject(method = "addEntity", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkMap;addEntity(Lnet/minecraft/world/entity/Entity;)V"), require = 0)
    private void rustcore$armAdd(CallbackInfo ci) {
        Threads.armSameThreadOnce();
    }

    @Inject(method = "removeEntity", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkMap;removeEntity(Lnet/minecraft/world/entity/Entity;)V"), require = 0)
    private void rustcore$armRemove(CallbackInfo ci) {
        Threads.armSameThreadOnce();
    }

    @Inject(method = {"addEntity", "removeEntity"}, at = @At("RETURN"))
    private void rustcore$clear(CallbackInfo ci) {
        Threads.clearSameThreadOnce();
    }
}
