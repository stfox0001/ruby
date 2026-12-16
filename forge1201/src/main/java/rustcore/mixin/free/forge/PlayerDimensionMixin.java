package rustcore.mixin.free.forge;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/** Forge only (ITeleporter). Part 1e: ServerPlayer overrides changeDimension; the same stopAll before any original code. */
@Mixin(ServerPlayer.class)
abstract class PlayerDimensionMixin {
    @Inject(method = "changeDimension(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraftforge/common/util/ITeleporter;)Lnet/minecraft/world/entity/Entity;", at = @At("HEAD"), remap = false)
    private void rustcore$stopForDimension(CallbackInfoReturnable<Entity> cir) {
        Threads.stopAll("dimension");
    }
}
