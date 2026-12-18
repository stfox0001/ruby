package rustcore.mixin.free;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.spongepowered.asm.mixin.Mixin;
import rustcore.free.ChunkWait;

/** 1.21.9+: wrap the per-packet body, including vanilla's packet-error handling. */
@Mixin(targets = "net.minecraft.network.PacketProcessor$ListenerAndPacket")
abstract class ChunkWaitPacketMixin {
    @WrapMethod(method = "handle()V", require = 1)
    private void rustcore$scopePacket(Operation<Void> original) {
        if (!ChunkWait.active()) {
            original.call();
            return;
        }
        ChunkWait.runPacketTask(() -> original.call());
    }
}
