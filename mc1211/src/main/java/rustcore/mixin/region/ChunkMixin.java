package rustcore.mixin.region;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Level.setBlock has stopped the others before it comes here. This is for who writes to the chunk itself, and for block entities made while reading. */
@Mixin(LevelChunk.class)
abstract class ChunkMixin {
    @Inject(method = "setBlockState", at = @At("HEAD"))
    private void rustcore$chunkBlock(CallbackInfoReturnable<BlockState> cir) {
        Phase.hold(Why.BLOCK);
    }

    @Inject(method = "setBlockEntity", at = @At("HEAD"))
    private void rustcore$chunkBlockEntity(CallbackInfo ci) {
        Phase.hold(Why.BLOCK_ENTITY);
    }

    @Inject(method = "removeBlockEntity", at = @At("HEAD"))
    private void rustcore$chunkNoBlockEntity(CallbackInfo ci) {
        Phase.hold(Why.BLOCK_ENTITY);
    }
}
