package rustcore.mixin.free;

import net.minecraft.util.debug.LevelDebugSynchronizers;
import org.spongepowered.asm.mixin.Mixin;

/** Plugin protects the live debug state while region workers publish events. */
@Mixin(LevelDebugSynchronizers.class)
abstract class DebugSynchronizersMixin {}
