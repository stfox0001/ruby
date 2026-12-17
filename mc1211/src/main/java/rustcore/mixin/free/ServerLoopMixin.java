package rustcore.mixin.free;

import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.Global;
import rustcore.free.ServerTimes;

/** Part 1d (plan section 2, loop of the Server thread): runServer calls Global.tick instead of tickServer. */
@Mixin(MinecraftServer.class)
abstract class ServerLoopMixin implements ServerTimes {
    @Shadow
    private int tickCount;
    // 1.21: tick times in nanoseconds (tickTimesNanos plus the running sum aggregatedTickTimesNanos), the smoothed average is
    // smoothedTickTimeMillis, and the next tick is planned in nanoseconds (nextTickTimeNanos).
    @Shadow
    @Final
    private long[] tickTimesNanos;
    @Shadow
    private long aggregatedTickTimesNanos;
    @Shadow
    private float smoothedTickTimeMillis;
    @Shadow
    private long nextTickTimeNanos;

    // The game now drains network work separately from BlockableEventLoop tasks.
    @Redirect(method = {"runServer", "waitUntilNextTick"}, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"), require = 1) // 1.21.9 drains only in waitUntilNextTick
    private void rustcore$packets(net.minecraft.network.PacketProcessor packets) {
        if (!Global.deferPackets((MinecraftServer) (Object) this)) packets.processQueuedPackets();
    }

    /** Server thread only: inside Global.tick, whose own tickServer call (the window) must run the original. */
    @org.spongepowered.asm.mixin.Unique
    private static boolean rustcore$inGlobal;

    @Redirect(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;tickServer(Ljava/util/function/BooleanSupplier;)V"))
    private void rustcore$globalTick(MinecraftServer self, BooleanSupplier haveTime) {
        // Between two ticks: free regions start here once the mod scan passed (late install); the rest of this tick runs with them.
        Global.activateIfReady(self);
        Global g = Global.WINDOW ? Global.current() : null;
        if (g == null) {
            self.tickServer(haveTime);
            return;
        }
        rustcore$inGlobal = true;
        try {
            g.tick(self, haveTime);
        } finally {
            rustcore$inGlobal = false;
        }
    }

    /**
     * T1: a mod that runs its own server loop and calls tickServer itself (Carpet's modifiedRunLoop cancels the loop of runServer) never
     * reaches the call above; such a tickServer goes through Global.tick here. Inside Global.tick (and without free regions) the original runs.
     */
    @org.spongepowered.asm.mixin.injection.Inject(method = "tickServer", at = @At("HEAD"), cancellable = true)
    private void rustcore$tickFromOtherLoop(BooleanSupplier haveTime, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (rustcore$inGlobal) return;
        if (Thread.currentThread() == ((MinecraftServer) (Object) this).getRunningThread()) Global.activateIfReady((MinecraftServer) (Object) this);
        Global g = Global.WINDOW ? Global.current() : null;
        // Only the Server thread's own loop; a call from another thread (a script on a region thread) keeps the original behaviour.
        if (g == null || Thread.currentThread() != ((MinecraftServer) (Object) this).getRunningThread()) return;
        ci.cancel();
        rustcore$inGlobal = true;
        try {
            g.tick((MinecraftServer) (Object) this, haveTime);
        } finally {
            rustcore$inGlobal = false;
        }
    }

    /** Part 1e: the pool ends before the original stop saves anything. Normally it has already ended at the loop exit (below). */
    @org.spongepowered.asm.mixin.injection.Inject(method = "stopServer", at = @At("HEAD"))
    private void rustcore$stopRegions(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    /**
     * R16: the pool ends as soon as the loop of runServer ends, before anything of the stop runs: here before {@code stopped = true}
     * in the finally block, so before stopServer and Fabric's SERVER_STOPPING at its head (Forge's ServerStoppingEvent comes even earlier,
     * see free.forge.StoppingMixin). In the original nothing ticks any more there.
     */
    @org.spongepowered.asm.mixin.injection.Inject(method = "runServer", at = @At(value = "FIELD", target = "Lnet/minecraft/server/MinecraftServer;stopped:Z", opcode = org.objectweb.asm.Opcodes.PUTFIELD))
    private void rustcore$stopRegionsAtLoopEnd(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    /** R16: on a crash the pool ends before the crash report and onServerCrash, as nothing ticks there in the original. */
    @org.spongepowered.asm.mixin.injection.Inject(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;constructOrExtractCrashReport(Ljava/lang/Throwable;)Lnet/minecraft/CrashReport;"))
    private void rustcore$stopRegionsOnCrash(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    @Override
    public void rustcore$addTickTime(long nanos) {
        tickTimesNanos[tickCount % 100] += nanos;
        aggregatedTickTimesNanos += nanos;
        smoothedTickTimeMillis += (float) nanos / 1000000.0F * 0.19999999F;
    }

    @Override
    public void rustcore$keepAlive(long behindMs) {
        long floor = net.minecraft.Util.getNanos() - behindMs * 1_000_000L;
        if (nextTickTimeNanos < floor) nextTickTimeNanos = floor;
    }

    @Override
    public int rustcore$tickCountField() {
        return tickCount;
    }
}
