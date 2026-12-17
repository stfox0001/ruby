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

/** Loop of the Server thread: runServer calls Global.tick instead of tickServer. */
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
     * A mod that runs its own server loop and calls tickServer itself (Carpet's modifiedRunLoop cancels the loop of runServer) never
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

    /** Free mode: the pool ends before the original stop saves anything. Normally it has already ended at the loop exit (below). */
    @org.spongepowered.asm.mixin.injection.Inject(method = "stopServer", at = @At("HEAD"))
    private void rustcore$stopRegions(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    /**
     * The pool ends as soon as the loop of runServer ends, before anything of the stop runs: here before {@code stopped = true}
     * in the finally block, so before stopServer and Fabric's SERVER_STOPPING at its head (Forge's ServerStoppingEvent comes even earlier,
     * see free.forge.StoppingMixin). In the original nothing ticks any more there.
     */
    @org.spongepowered.asm.mixin.injection.Inject(method = "runServer", at = @At(value = "FIELD", target = "Lnet/minecraft/server/MinecraftServer;stopped:Z", opcode = org.objectweb.asm.Opcodes.PUTFIELD))
    private void rustcore$stopRegionsAtLoopEnd(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    /** On a crash the pool ends before the crash report and onServerCrash, as nothing ticks there in the original. */
    @org.spongepowered.asm.mixin.injection.Inject(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;constructOrExtractCrashReport(Ljava/lang/Throwable;)Lnet/minecraft/CrashReport;"))
    private void rustcore$stopRegionsOnCrash(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Global.stopping((MinecraftServer) (Object) this);
    }

    // Window sub-timers (-Druby.report=on only; without it each hook is one constant test): marks inside tickChildren, so the
    // window time splits into ServerTickEvent pre, functions, levels, connections (packets and ServerPlayer.doTick), the player list and
    // the rest. require = 0: a loader that moved one of these calls only loses that mark (its time goes to the next part).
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

    /**
     * A save (the autosave of tickServer, /save-all, a mod's save) inside a window held by the STOP makes
     * the window a full park first, so no chunk, entity or block entity list is saved half way through a region's tick (Global.fullParkNow).
     */
    @org.spongepowered.asm.mixin.injection.Inject(method = {"saveAllChunks", "saveEverything"}, at = @At("HEAD"))
    private void rustcore$fullParkForSave(boolean suppressLog, boolean flush, boolean forced, org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> cir) {
        Global.fullParkNow("save");
    }

    /**
     * /reload and a data pack change. Inside a window held by the STOP the window becomes a full park first. Called on the Server
     * thread (/reload, a data pack change), vanilla 1.20.1 waits for the future inside the call (managedBlock), so the apply runs under
     * this upgrade and the future is already done at RETURN. Only a reload started from another thread returns a pending future: until
     * it completes (its apply runs later as a server task, in a window) every window is a full park (Global.reloadStarted). Either way
     * tags, recipes and registries never change under a region in the middle of its tick, except where the upgrade is refused (inside a
     * step body: there the reload, apply included, runs under the STOP, as a save step does; counted as refused).
     */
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
