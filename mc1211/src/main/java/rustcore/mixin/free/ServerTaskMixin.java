package rustcore.mixin.free;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;

/**
 * Part 1e (plan section 8): tasks for the server (packets from the network threads, server.execute from region threads and others) run
 * in the next window with all regions held, not in the Server thread's idle time while regions run. Other loops are not touched.
 *
 * <p>Two consequences are handled here as well: managedBlock on the Server thread inside the window takes the tasks from the window
 * queue (pollTask), and a region thread that asks the server for a result it may wait for (submit, submitAsync, executeBlocking) gets it
 * at once, with all other regions stopped (Global.runHere), instead of waiting for a window that waits for it. server.execute from a region
 * thread inside a unit also runs at once, as the original does on the Server thread outside a task.
 */
@Mixin(BlockableEventLoop.class)
abstract class ServerTaskMixin {
    @Inject(method = "schedule(Ljava/lang/Runnable;)V", at = @At("HEAD"), cancellable = true)
    private void rustcore$toWindow(Runnable task, CallbackInfo ci) {
        if (Global.tellWindow(this, task)) ci.cancel();
    }

    /**
     * server.execute (and executeIfPossible, which calls it) from a region thread inside a unit: the original runs it at once, because region
     * code was on the Server thread outside a task there (for example the POI update of ServerLevel.onBlockStateChange in the same tick).
     * It runs here at once as well, with the other regions stopped (Global.runHere), not in the next window. The STOP is given back when the
     * task returns, unless the unit held it before or a stopAll inside the task wants it until the unit ends (R5S).
     */
    @Inject(method = "execute", at = @At("HEAD"), cancellable = true)
    private void rustcore$executeHere(Runnable task, CallbackInfo ci) {
        // A mod's task that waits for the Server thread would queue itself again here without end: the original queues it (schedule, so the
        // next window), as it does for any thread but the Server thread.
        if (Global.loopsHere(this, task)) return;
        if (Global.poiHere(this, task)) {
            rustcore.free.Threads.leafLock();
            rustcore.free.Threads.taskIn(task);
            try {
                task.run();
            } finally {
                rustcore.free.Threads.taskOut();
                rustcore.free.Threads.leafUnlock();
            }
            ci.cancel();
            return;
        }
        int here = Global.runHere(this);
        if (here != 0) {
            rustcore.free.Threads.taskIn(task);
            try {
                task.run();
            } finally {
                rustcore.free.Threads.taskOut();
                Global.endHere(here);
            }
            ci.cancel();
        }
    }

    @Inject(method = "pollTask", at = @At("HEAD"), cancellable = true)
    private void rustcore$pollWindow(CallbackInfoReturnable<Boolean> cir) {
        // While part 1e loops the original never runs for the server: outside the window it would run the server's own queue (a packet
        // that came in late at the switch) on the Server thread while regions tick.
        int r = Global.pollWindow(this);
        if (r >= 0) cir.setReturnValue(r > 0);
    }

    @Inject(method = "submit(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"), cancellable = true)
    private void rustcore$submitHere(Supplier<?> task, CallbackInfoReturnable<CompletableFuture<?>> cir) {
        // The caller keeps using the result computed under the STOP: the STOP stays until the unit ends (R5S).
        if (Global.runHere(this) != 0) cir.setReturnValue(rustcore$now(task));
    }

    @Inject(method = "submit(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"), cancellable = true)
    private void rustcore$submitRunHere(Runnable task, CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        int here = Global.runHere(this);
        if (here != 0) {
            cir.setReturnValue(rustcore$now(() -> {
                task.run();
                return null;
            }));
            Global.endHere(here);
        }
    }

    /** executeBlocking calls this off the Server thread. */
    @Inject(method = "submitAsync", at = @At("HEAD"), cancellable = true)
    private void rustcore$submitAsyncHere(Runnable task, CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        int here = Global.runHere(this);
        if (here != 0) {
            cir.setReturnValue(rustcore$now(() -> {
                task.run();
                return null;
            }));
            Global.endHere(here);
        }
    }

    @org.spongepowered.asm.mixin.Unique
    /** As CompletableFuture.supplyAsync completes: with the value, or exceptionally with what the task threw. */
    private static <V> CompletableFuture<V> rustcore$now(Supplier<V> task) {
        try {
            return CompletableFuture.completedFuture(task.get());
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }
}
