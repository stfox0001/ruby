package rustcore.mixin.free;

import net.minecraft.util.debug.ServerDebugSubscribers;
import org.spongepowered.asm.mixin.Mixin;

/** Plugin protects the live debug state while region workers publish events. */
@Mixin(ServerDebugSubscribers.class)
abstract class DebugSubscribersMixin {}
