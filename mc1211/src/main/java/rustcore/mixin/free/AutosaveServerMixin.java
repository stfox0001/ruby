package rustcore.mixin.free;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.AutosaveSpread;

/** Marks the timed autosave of tickServer; any other save is whole before it returns. */
@Mixin(MinecraftServer.class)
abstract class AutosaveServerMixin {
    @org.spongepowered.asm.mixin.Shadow private int emptyTicks;
    @org.spongepowered.asm.mixin.Shadow protected abstract int pauseWhileEmptySeconds();

    @Redirect(method = "autoSave", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;saveEverything(ZZZ)Z"))
    private boolean rustcore$autosave(MinecraftServer server, boolean quiet, boolean flush, boolean force) {
        // No later region ticks to drain queues when the empty server pauses.
        int limit = pauseWhileEmptySeconds() * 20;
        if (limit > 0 && emptyTicks >= limit) return server.saveEverything(quiet, flush, force);
        return AutosaveSpread.timed(server, quiet, flush, force);
    }
}
