package rustcore.mixin.free;

import net.minecraft.server.TickTask;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.ChunkWait;

/** Sets the task scope in the body shared by vanilla, WindowQueue and direct TickTask callers. */
@Mixin(TickTask.class)
abstract class ChunkWaitTickTaskMixin {
    @Redirect(method = "run()V", remap = false, require = 1,
        at = @At(value = "INVOKE", target = "Ljava/lang/Runnable;run()V", remap = false))
    private void rustcore$scopeTask(Runnable body) {
        ChunkWait.runTickTask(body);
    }
}
