package rustcore.mixin.free;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.ChunkWait;
import rustcore.free.FreeLevel;

/** Block entity tickers and fresh block entities go to the region that owns their position. */
@Mixin(Level.class)
abstract class LevelMixin {
    @WrapOperation(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/ChunkSource;getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"),
        require = 1)
    private ChunkAccess rustcore$movementLookup(ChunkSource source, int x, int z, ChunkStatus status, boolean load,
                                               Operation<ChunkAccess> next) {
        if (!ChunkWait.hasMove(source)) return next.call(source, x, z, status, load);
        return ChunkWait.levelLookup(source, x, z, status, load, () -> next.call(source, x, z, status, load));
    }

    @Inject(method = "addBlockEntityTicker", at = @At("HEAD"), cancellable = true)
    private void rustcore$ticker(TickingBlockEntity ticker, CallbackInfo ci) {
        FreeLevel fl = FreeLevel.of(this);
        if (fl == null) return;
        fl.addTicker(ticker);
        ci.cancel();
    }

    /** The original answers null off its own thread; a region thread reads block entities as the Server thread does. */
    @Inject(method = "getBlockEntity", at = @At("HEAD"), cancellable = true)
    private void rustcore$blockEntity(net.minecraft.core.BlockPos pos, org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<BlockEntity> cir) {
        if (!rustcore.free.Threads.onRegionThread()) return;
        Level self = (Level) (Object) this;
        if (self.isClientSide()) return;
        cir.setReturnValue(self.isOutsideBuildHeight(pos) ? null : self.getChunkAt(pos).getBlockEntity(pos, net.minecraft.world.level.chunk.LevelChunk.EntityCreationType.IMMEDIATE));
    }

    /** The original subTickCount++, made atomic: region threads of one level schedule ticks at once. Same sequence on one thread. */
    @Unique
    private final AtomicLong rustcore$subTick = new AtomicLong();

    @Inject(method = "nextSubTickCount", at = @At("HEAD"), cancellable = true)
    private void rustcore$nextSub(org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Long> cir) {
        cir.setReturnValue(rustcore$subTick.getAndIncrement());
    }

}
