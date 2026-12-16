package rustcore.mixin;

import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import rustcore.ChunkLimit;

/** The original lets each dimension work on 4 chunks for players at a time, however many cores there are. */
@Mixin(DistanceManager.class)
abstract class DistanceManagerMixin {
    @ModifyConstant(method = "<init>", constant = @Constant(intValue = 4))
    private int rustcore$chunksAtOnce(int original) {
        return ChunkLimit.atOnce(original);
    }
}
