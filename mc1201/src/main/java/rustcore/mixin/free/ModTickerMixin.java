package rustcore.mixin.free;

import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import rustcore.free.ModLanes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The outer ticker is a vanilla wrapper, so take the lane of the actual block entity here. */
@Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$BoundTickingBlockEntity")
abstract class ModTickerMixin {
    @Shadow @Final private BlockEntity blockEntity;

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void rustcore$modLane(CallbackInfo ci) {
        if (ModLanes.needsServer(blockEntity)) {
            TickingBlockEntity ticker = (TickingBlockEntity) (Object) this;
            ModLanes.enqueue(() -> {
                if (!ticker.isRemoved() && blockEntity.getLevel() != null
                        && blockEntity.getLevel().hasChunkAt(blockEntity.getBlockPos())) ticker.tick();
            });
            ci.cancel();
        } else ModLanes.work(blockEntity);
    }
}
