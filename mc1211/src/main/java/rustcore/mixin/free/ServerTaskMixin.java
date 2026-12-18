package rustcore.mixin.free;

import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Global;

/** Routes server BlockableEventLoop tasks to the next window instead of running while regions tick,
 * and runs region-thread execute/submit calls inline under STOP (or LEAF for local POI updates). */
@Mixin(BlockableEventLoop.class)
abstract class ServerTaskMixin {
    // Wrap at managedBlock head rather than getChunk INVOKE so C2ME redirects stay intact.
    @ModifyVariable(method = "managedBlock(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 1)
    private BooleanSupplier rustcore$releaseWhileWaiting(BooleanSupplier ready) {
        return rustcore.free.ChunkWait.wrapWait(this, ready);
    }

    // Guard the evaluated supplier directly in case a prologue bypassed the modified local.
    @Redirect(method = "managedBlock(Ljava/util/function/BooleanSupplier;)V",
        at = @At(value = "INVOKE", target = "Ljava/util/function/BooleanSupplier;getAsBoolean()Z", remap = false), require = 1)
    private boolean rustcore$testWait(BooleanSupplier ready) {
        return rustcore.free.ChunkWait.testWait(this, ready);
    }

    @Inject(method = "schedule(Ljava/lang/Runnable;)V", at = @At("HEAD"), cancellable = true)
    private void rustcore$toWindow(Runnable task, CallbackInfo ci) {
        if (Global.tellWindow(this, task)) ci.cancel();
    }

    /** Runs region-thread server.execute inline (matching vanilla) under LEAF for local POI or task-scoped STOP. */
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
        // Never drain the server's native queue outside a window while regions are ticking.
        int r = Global.pollWindow(this);
        if (r >= 0) cir.setReturnValue(r > 0);
    }

    @Inject(method = "submit(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"), cancellable = true)
    private void rustcore$submitHere(Supplier<?> task, CallbackInfoReturnable<CompletableFuture<?>> cir) {
        // Keep STOP until unit end because the caller continues using the returned value.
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
    private static <V> CompletableFuture<V> rustcore$now(Supplier<V> task) {
        try {
            return CompletableFuture.completedFuture(task.get());
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }
}
