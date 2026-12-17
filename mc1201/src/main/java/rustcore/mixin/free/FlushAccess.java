package rustcore.mixin.free;

import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Whether packets are held back until the end of the tick (LandWait). */
@Mixin(ServerCommonPacketListenerImpl.class)
public interface FlushAccess {
    @Accessor("suspendFlushingOnServerThread")
    boolean rustcore$flushHeld();
}
