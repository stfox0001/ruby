package rustcore.mixin.free;

import java.util.List;
import java.util.Map;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The late install of free regions (rustcore.free.LateStart): a level's torch toggle history moves into its regions (R2). */
@Mixin(RedstoneTorchBlock.class)
public interface TorchTogglesAccess {
    @Accessor("RECENT_TOGGLES")
    static Map<BlockGetter, List<RedstoneTorchBlock.Toggle>> rustcore$recent() {
        throw new AssertionError();
    }
}
