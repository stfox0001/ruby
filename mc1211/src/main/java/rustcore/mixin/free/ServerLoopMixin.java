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

/** Redirects the server tick loop through Global.tick and stops the region pool on exit or crash. */
@Mixin(MinecraftServer.class)
abstract class ServerLoopMixin implements ServerTimes {
    @Shadow
    private int tickCount;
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

    /** Server thread only: prevents re-entering Global.tick from its own tickServer window call. */
    @org.spongepowered.asm.mixin.Unique
    private static boolean rustcore$inGlobal;

    @Redirect(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;tickServer(Ljava/util/function/BooleanSupplier;)V"))
    private void rustcore$globalTick(MinecraftServer self, BooleanSupplier haveTime) {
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

    /** Intercepts tickServer calls from mods that replace runServer (such as Carpet), routing them through Global.tick. */
    @org.spongepowered.asm.mixin.injection.Inject(method = "tickServer", at = @At("HEAD"), cancellable = true)
    private void rustcore$tickFromOtherLoop(BooleanSupplier haveTime, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (rustcore$inGlobal) return;
        if (Thread.currentThread() == ((MinecraftServer) (Object) this).getRunningThread()) Global.activateIfReady((MinecraftServer) (Object) this);
        Global g = Global.WINDOW ? Global.current() : null;
        if (g == null || Thread.currentThread() != ((MinecraftServer) (Object) this).getRunningThread()) return;
        ci.cancel();
        rustcore$inGlobal = true;
        try {
            g.tick((MinecraftServer) (Object) this, haveTime);
        } finally {
            rustcore$inGlobal = false;
        }
    }

    @com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod(
        method = "reloadResources(Ljava/util/Collection;)Ljava/util/concurrent/CompletableFuture;", require = 1)
    private java.util.concurrent.CompletableFuture<Void> rustcore$movementWaitReload(java.util.Collection<String> packs,
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<java.util.concurrent.CompletableFuture<Void>> original) {
        return Global.chunkWaitReload((MinecraftServer) (Object) this, () -> original.call(packs));
    }

    /** Part 1e: the pool ends before the original stop saves anything. Normally it has already ended at the loop exit (below). */
    @org.spongepowered.asm.mixin.injection.Inject(method = "stopServer", at = @At("HEAD"))
    private void rustcore$stopRegions(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    /** Stops the region pool at runServer exit before stopped=true, stopServer, or stopping events run. */
    @org.spongepowered.asm.mixin.injection.Inject(method = "runServer", at = @At(value = "FIELD", target = "Lnet/minecraft/server/MinecraftServer;stopped:Z", opcode = org.objectweb.asm.Opcodes.PUTFIELD))
    private void rustcore$stopRegionsAtLoopEnd(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    /** Stops the region pool on crash before crash-report construction so nothing ticks during crash handling. */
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
