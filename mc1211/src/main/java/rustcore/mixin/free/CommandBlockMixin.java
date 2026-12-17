package rustcore.mixin.free;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.CommandBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.LocalCommands;

/** A command block's tick from a region waits for the next window, where every region stands still anyway (LocalCommands.later). */
@Mixin(CommandBlock.class)
abstract class CommandBlockMixin {
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void rustcore$later(BlockState state, ServerLevel level, BlockPos pos, RandomSource random, CallbackInfo ci) {
        if (LocalCommands.later(level, pos)) ci.cancel();
    }
}
