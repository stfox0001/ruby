package rustcore.mixin.free;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** R2: position and time of a redstone torch toggle, so that FreeLevel.move can hand the history over with the land. */
@Mixin(RedstoneTorchBlock.Toggle.class)
public interface TorchToggleAccess {
    @Accessor("pos")
    BlockPos rustcore$pos();

    @Accessor("when")
    long rustcore$when();
}
