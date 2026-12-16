package rustcore.mixin.free;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * check4-c2me (rustcore.free.Contain): after a failed start-up check 4, an entity that a region thread removes stops
 * being tracked (ServerChunkCache.removeEntity, ChunkMap.removeEntity) on the Server thread at the level barrier or next window. The entity has already
 * left the level; only the tracker entry and the remove packets wait. Adds are handed whole (ServerLevelMixin.addEntity).
 */
@Mixin(ServerChunkCache.class)
abstract class ContainTrackMixin {
    @Inject(method = "removeEntity", at = @At("HEAD"), cancellable = true)
    private void rustcore$containRemove(Entity entity, CallbackInfo ci) {
        if (rustcore.free.Contain.handOffUntrack((ServerChunkCache) (Object) this, entity)) ci.cancel();
    }
}
