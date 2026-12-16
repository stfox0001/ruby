package rustcore.mixin.free;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.TickerPos;

/**
 * Optimisation plan item 5 (sleeping block entities of Canary / Radium / Lithium): a wrapper is made for one block entity position
 * (LevelChunk.tickersInLevel is keyed by it) with a ticker that has the position; it is remembered here, because a sleeping
 * wrapper answers getPos() with null.
 */
@Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$RebindableTickingBlockEntityWrapper")
abstract class TickerPosMixin implements TickerPos {
    @Shadow
    private TickingBlockEntity ticker;

    @Unique
    private BlockPos rustcore$pos;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void rustcore$made(CallbackInfo ci) {
        rustcore$pos = ticker.getPos();
    }

    @Inject(method = "rebind", at = @At("HEAD"))
    private void rustcore$rebind(TickingBlockEntity next, CallbackInfo ci) {
        if (rustcore$pos == null) rustcore$pos = next.getPos();
    }

    @Override
    public BlockPos rustcore$pos() {
        return rustcore$pos;
    }
}
