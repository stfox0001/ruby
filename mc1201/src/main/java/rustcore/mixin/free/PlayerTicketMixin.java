package rustcore.mixin.free;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/** Queues player-ticket mutations in manager FIFO and drains older work before direct changes. In modded free mode mutate only in the
 * parked server window.
 * Drain the spawn-distance tracker before regions resume; their mob-cap queries must never concurrently process its queued updates.
 * Lockstep retains the original route. */
@Mixin(DistanceManager.class)
abstract class PlayerTicketMixin implements rustcore.free.PlayerTicketQueue {
    @Shadow
    @Final
    Executor mainThreadExecutor;

    @Unique
    private final ConcurrentLinkedQueue<Runnable> rustcore$players = new ConcurrentLinkedQueue<>();
    @Unique
    private boolean rustcore$draining;

    @Inject(method = "addPlayer", at = @At("HEAD"), cancellable = true)
    private void rustcore$addPlayer(SectionPos pos, ServerPlayer player, CallbackInfo ci) {
        DistanceManager self = (DistanceManager) (Object) this;
        if (rustcore$later(() -> self.addPlayer(pos, player))) ci.cancel();
    }

    @Inject(method = "removePlayer", at = @At("HEAD"), cancellable = true)
    private void rustcore$removePlayer(SectionPos pos, ServerPlayer player, CallbackInfo ci) {
        DistanceManager self = (DistanceManager) (Object) this;
        if (rustcore$later(() -> self.removePlayer(pos, player))) ci.cancel();
    }

    /** True if the call was queued (region thread, or modded mode outside a window while region threads may run). Elsewhere the queued
     * calls run first and the original goes on. */
    @Unique
    private boolean rustcore$later(Runnable again) {
        if (Threads.onRegionThread() || !rustcore.free.Global.playerTrackersFree()) {
            rustcore$players.add(again);
            mainThreadExecutor.execute(this::rustcore$drain);
            return true;
        }
        rustcore$drain();
        return false;
    }

    @Override
    public void rustcore$drainPlayers() {
        rustcore$drain();
    }

    @Unique
    private void rustcore$drain() {
        if (rustcore$draining || Threads.onRegionThread() || !rustcore.free.Global.playerTrackersFree()) return;
        rustcore$draining = true;
        try {
            for (Runnable r; (r = rustcore$players.poll()) != null; ) r.run();
        } finally {
            rustcore$draining = false;
        }
    }
}
