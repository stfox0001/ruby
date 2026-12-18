package rustcore.mixin.free;

import java.util.Queue;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The server's own task queue. When the free-mode loop begins, the tasks that came in before it (packets, server.execute) run
 * once on the Server thread before any region thread starts (rustcore.free.WindowQueue.drainServer); later ones go to the window queue.
 */
@Mixin(BlockableEventLoop.class)
public interface LoopQueueAccess {
    @Accessor("pendingRunnables")
    Queue<Runnable> rustcore$pending();
}
