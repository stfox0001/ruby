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

/** Redirects the Server-thread tick loop through Global.tick and coordinates pool shutdown and window parks. */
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

    /** Routes custom server loops (e.g. Carpet's modifiedRunLoop) through Global.tick on the Server thread. */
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

    @org.spongepowered.asm.mixin.injection.Inject(method = "stopServer", at = @At("HEAD"))
    private void rustcore$stopRegions(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    /** Stops the region pool when the runServer loop exits, before stopServer and shutdown hooks run. */
    @org.spongepowered.asm.mixin.injection.Inject(method = "runServer", at = @At(value = "FIELD", target = "Lnet/minecraft/server/MinecraftServer;stopped:Z", opcode = org.objectweb.asm.Opcodes.PUTFIELD))
    private void rustcore$stopRegionsAtLoopEnd(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    /** Stops the region pool before crash reporting so no region ticks during crash handling. */
    @org.spongepowered.asm.mixin.injection.Inject(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;constructOrExtractCrashReport(Ljava/lang/Throwable;)Lnet/minecraft/CrashReport;"))
    private void rustcore$stopRegionsOnCrash(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    // Optional window phase markers for -Druby.report=on; require = 0 tolerates loader rewrites.
    @org.spongepowered.asm.mixin.injection.Inject(method = "tickChildren", at = @At("HEAD"), require = 0)
    private void rustcore$markChildren(BooleanSupplier haveTime, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (Global.reportOn()) Global.windowMark(Global.MARK_SERVER_PRE);
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = "tickChildren", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/ServerFunctionManager;tick()V", shift = At.Shift.AFTER), require = 0)
    private void rustcore$markFunctions(BooleanSupplier haveTime, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (Global.reportOn()) Global.windowMark(Global.MARK_FUNCTIONS);
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = "tickChildren", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/network/ServerConnectionListener;tick()V"), require = 0)
    private void rustcore$markLevels(BooleanSupplier haveTime, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (Global.reportOn()) Global.windowMark(Global.MARK_LEVEL_EVENTS);
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = "tickChildren", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/network/ServerConnectionListener;tick()V", shift = At.Shift.AFTER), require = 0)
    private void rustcore$markConnections(BooleanSupplier haveTime, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (Global.reportOn()) Global.windowMark(Global.MARK_CONNECTIONS);
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = "tickChildren", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/players/PlayerList;tick()V", shift = At.Shift.AFTER), require = 0)
    private void rustcore$markPlayers(BooleanSupplier haveTime, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (Global.reportOn()) Global.windowMark(Global.MARK_PLAYERS);
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = "tickChildren", at = @At("RETURN"), require = 0)
    private void rustcore$markChildrenEnd(BooleanSupplier haveTime, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (Global.reportOn()) Global.windowMark(Global.MARK_CHILDREN_REST);
    }

    /** Upgrades a STOP window to a full park before saving so no region is saved mid-tick. */
    @org.spongepowered.asm.mixin.injection.Inject(method = {"saveAllChunks", "saveEverything"}, at = @At("HEAD"))
    private void rustcore$fullParkForSave(boolean suppressLog, boolean flush, boolean forced, org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> cir) {
        Global.fullParkNow("save");
    }

    /** Upgrades a STOP window to a full park before resource reload; off-thread reloads keep
     * windows parked via Global.reloadStarted until the returned future completes. */
    @org.spongepowered.asm.mixin.injection.Inject(method = "reloadResources", at = @At("HEAD"))
    private void rustcore$fullParkForReload(java.util.Collection<String> ids, org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<java.util.concurrent.CompletableFuture<Void>> cir) {
        Global.fullParkNow("reload");
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = "reloadResources", at = @At("RETURN"))
    private void rustcore$reloadPending(java.util.Collection<String> ids, org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<java.util.concurrent.CompletableFuture<Void>> cir) {
        Global.reloadStarted(cir.getReturnValue());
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
