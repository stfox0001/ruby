package rustcore.mixin.free;

import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import rustcore.free.Global;

/** COL1 (Global.wrapCarrying): a task the ChunkMap's main thread executor gets inside a carrying step becomes a step of the same section. */
@Mixin(BlockableEventLoop.class)
abstract class StepCarryMixin {
    @ModifyVariable(method = "execute", at = @At("HEAD"), argsOnly = true)
    private Runnable rustcore$carry(Runnable task) {
        return Global.carried(this, task);
    }
}
