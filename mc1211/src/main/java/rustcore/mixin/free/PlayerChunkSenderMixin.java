package rustcore.mixin.free;

import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.server.network.PlayerChunkSender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Global;

/**
 * Wraps PlayerChunkSender.pendingChunks in a synchronized LongSet when region threads are active,
 * since region threads and Server chunk steps mutate/query it concurrently while iteration runs in the window.
 */
@Mixin(PlayerChunkSender.class)
abstract class PlayerChunkSenderMixin {
    @Shadow
    @Final
    @Mutable
    private LongSet pendingChunks;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void rustcore$safePending(boolean memoryConnection, CallbackInfo ci) {
        if (Global.THREADS) pendingChunks = LongSets.synchronize(pendingChunks);
    }
}
