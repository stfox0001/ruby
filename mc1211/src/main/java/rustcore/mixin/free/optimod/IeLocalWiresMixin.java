package rustcore.mixin.free.optimod;

import java.util.List;
import java.util.Map;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.mods.WireIndex;

/** Tells the level's set of networks when this one gets something to do (WireIndex). */
@Pseudo
@Mixin(targets = "blusunrize.immersiveengineering.api.wires.LocalWireNetwork", remap = false)
abstract class IeLocalWiresMixin implements WireIndex.Net {
    @Shadow(remap = false) @Final private Map<?, ?> handlers;
    @Shadow(remap = false) private List<Runnable> runNextTick;
    @Unique private volatile WireIndex.Nets rustcore$nets;

    @Override public boolean rustcore$idle() {
        if (!runNextTick.isEmpty()) return false;
        for (Object h : handlers.values()) if (rustcore.mods.WireTick.ticks(h)) return false;
        return true;
    }

    @Override public void rustcore$owner(WireIndex.Nets nets) {
        rustcore$nets = nets;
    }

    @Unique private void rustcore$wake() {
        WireIndex.Nets n = rustcore$nets;
        if (n != null) n.wake(this);
    }

    @Inject(method = "addAsFutureTask", at = @At("TAIL"), remap = false)
    private void rustcore$task(Runnable task, CallbackInfo ci) {
        rustcore$wake();
    }

    @Inject(method = "addRequestedHandlers", at = @At("RETURN"), remap = false)
    private void rustcore$handlers(CallbackInfo ci) {
        rustcore$wake();
    }

    @Inject(method = "merge", at = @At("RETURN"), remap = false)
    private void rustcore$merged(CallbackInfoReturnable<?> cir) {
        if (cir.getReturnValue() != null) ((IeLocalWiresMixin) cir.getReturnValue()).rustcore$wake();
    }
}
