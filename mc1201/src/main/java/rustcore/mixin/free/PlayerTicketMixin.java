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

/**
 * Free mode: player tickets (ChunkMap.updatePlayerStatus on a command teleport to another dimension, ChunkMap.move for a spectator
 * camera) changed on a region thread run later on the Server thread, like region tickets (RegionTicketMixin): the Server thread's
 * chunk part runs the same trackers meanwhile. They wait in one FIFO per manager, which the Server thread empties before any direct
 * addPlayer/removePlayer, so a direct call never overtakes a queued one (removePlayer of a chunk whose addPlayer still waits).
 *
 * <p>addPlayer/removePlayer also queue the update of the spawn-distance tracker (naturalSpawnChunkCounter), and
 * region threads run that tracker's updates through the mob cap (LocalMobCapCalculator -> ChunkMap.getPlayersCloseForSpawning ->
 * DistanceManager.hasPlayersNearby -> runAllUpdates). So in modded mode these changes now run only where no region thread can be in that
 * call: on the Server thread in a window (Global.playerTrackersFree). Elsewhere (a region thread, the chunk part or a park or upgrade wait
 * while regions run) they are queued, and the window runs them first (FreeLevel.windowBegin); the window's end then runs the tracker's
 * updates (FreeLevel.quietSpawnTracker) before any region ticks again. Before, a queued change ran in pollTask, which the Server thread
 * runs while regions tick. Lockstep and the modes without region threads are unchanged (playerTrackersFree is true there).
 */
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

    /**
     * True if the call was queued (region thread, or modded mode outside a window while region threads may run). Elsewhere the queued
     * calls run first and the original goes on.
     */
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
