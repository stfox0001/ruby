package rustcore.mixin.free.optimod;

import java.util.Iterator;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Create packs every change of the railways since the last tick at once, at the end of the tick; new land with many rails made that up to
 * 1.4 s. Here a tick sends for about 2 ms (at least a twentieth of what waits) and leaves the rest, in order, for the next ones. Create's
 * check that the clients have the same railways waits for 3 ticks without such a packet, so it still comes after the last one.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.TrackGraphSync", remap = false)
abstract class CreateGraphSyncMixin implements rustcore.mods.RailIndex.Sync {
    @Shadow(remap = false) List<Object> queuedPackets;
    @Shadow(remap = false) public abstract void serverTick();
    @Shadow(remap = false) private void flushGraphPacket() { throw new AssertionError(); }

    @Unique private boolean rustcore$all;
    @Unique private long rustcore$until;
    @Unique private int rustcore$sent, rustcore$least;

    @Inject(method = "serverTick", at = @At("HEAD"), remap = false)
    private void rustcore$begin(CallbackInfo ci) {
        rustcore$sent = 0;
        rustcore$least = queuedPackets.size() / 20 + 1;
        rustcore$until = rustcore.mods.RailIndex.ON && !rustcore$all && !rustcore.free.Lockstep.on() ? System.nanoTime() + 2_000_000L : 0;
    }

    @Redirect(method = "serverTick", at = @At(value = "INVOKE", target = "Ljava/util/Iterator;hasNext()Z"), remap = false)
    private boolean rustcore$more(Iterator<?> it) {
        if (!it.hasNext() || rustcore$until != 0 && rustcore$sent >= rustcore$least && System.nanoTime() > rustcore$until) return false;
        rustcore$sent++;
        return true;
    }

    // Even a batch of discarded packets must keep the roll call behind the remaining changes.
    @Inject(method = "serverTick", at = @At(value = "INVOKE", target = "Ljava/util/List;clear()V", shift = At.Shift.AFTER),
            cancellable = true, remap = false)
    private void rustcore$wait(CallbackInfo ci) {
        if (!queuedPackets.isEmpty()) ci.cancel();
    }

    /** Before a joining player gets the whole railways: older changes must not arrive after them. */
    @Override public void rustcore$sendAll() {
        flushGraphPacket();
        if (queuedPackets.isEmpty()) return;
        rustcore$all = true;
        try {
            serverTick();
        } finally {
            rustcore$all = false;
        }
    }

    @Redirect(method = "serverTick", at = @At(value = "INVOKE", target = "Ljava/util/List;clear()V"), remap = false)
    private void rustcore$sent(List<?> packets) {
        packets.subList(0, Math.min(rustcore$sent, packets.size())).clear();
    }
}
