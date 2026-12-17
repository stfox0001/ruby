package rustcore.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.SettledFluids;

@Mixin(ServerLevel.class)
abstract class ShadowServerLevelMixin {
    @Inject(method = "levelEvent", at = @At("HEAD"))
    private void rustcore$levelEvent(Player player, int type, BlockPos pos, int data, CallbackInfo ci) {
        SettledFluids.changed();
    }

    @Inject(method = "addFreshEntity", at = @At("HEAD"))
    private void rustcore$addEntity(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        SettledFluids.changed();
    }

    @Inject(method = "updateNeighborsAt(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/redstone/Orientation;)V", at = @At("HEAD"))
    private void rustcore$updateNeighbours(CallbackInfo ci) {
        SettledFluids.changed();
    }
}
