package rustcore.mixin.free;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lithium / Canary / Radium add getLoadedExistingBlockEntity to Level (util.block_entity_retrieval) and answer null off the level's
 * own thread, as vanilla getBlockEntity does (LevelMixin handles that one). Their hoppers use it to drop a cached neighbour inventory
 * when the neighbour changes (HopperBlockMixin.updateHopper -> invalidateCacheOnNeighborUpdate); on a region thread the null kept the
 * cache, so a hopper went on filling a composter through its stale InputContainer (techlab 16-core iron farm, tick 56). On a region
 * thread this answers what the mod's own code answers on the Server thread. Priority above 1000: applied after the mod merged the method.
 * For 1.21.1 Lithium (Fabric and NeoForge 0.15.x) and Radium 0.13.x name it lithium$getLoadedExistingBlockEntity, same body; the old
 * name stays for older forks.
 */
@Mixin(value = Level.class, priority = 1100)
abstract class LithiumBlockEntityMixin {
    @Inject(method = {"getLoadedExistingBlockEntity", "lithium$getLoadedExistingBlockEntity"}, at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void rustcore$loadedExisting(BlockPos pos, CallbackInfoReturnable<BlockEntity> cir) {
        if (!rustcore.free.Threads.onRegionThread()) return;
        Level self = (Level) (Object) this;
        if (self.isClientSide()) return;
        if (self.isOutsideBuildHeight(pos)) { cir.setReturnValue(null); return; }
        ChunkAccess c = self.getChunk(SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getZ()), ChunkStatus.FULL, false);
        cir.setReturnValue(c == null ? null : c.getBlockEntity(pos));
    }
}
