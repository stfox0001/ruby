package rustcore.mixin.region;

import java.util.ArrayList;
import java.util.Collection;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Region;
import rustcore.region.Why;

@Mixin(ServerLevel.class)
abstract class ServerLevelMixin {
    /** Walks all mobs of the level and gives new paths to some. */
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"), cancellable = true)
    private void rustcore$blockUpdated(BlockPos pos, BlockState from, BlockState to, int flags, CallbackInfo ci) {
        Region r = Phase.stop(Why.BLOCK);
        if (r == null) return;
        ci.cancel();
        try {
            ((ServerLevel) (Object) this).sendBlockUpdated(pos, from, to, flags);
        } finally {
            r.leave();
        }
    }

    // 1.21: ServerLevel overrides only the 13-argument explode (including weighted block particles); every other overload of Level delegates to it.
    @Inject(method = "explode(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/damagesource/DamageSource;Lnet/minecraft/world/level/ExplosionDamageCalculator;DDDFZLnet/minecraft/world/level/Level$ExplosionInteraction;Lnet/minecraft/core/particles/ParticleOptions;Lnet/minecraft/core/particles/ParticleOptions;Lnet/minecraft/util/random/WeightedList;Lnet/minecraft/core/Holder;)V", at = @At("HEAD"), cancellable = true)
    private void rustcore$explode(Entity source, DamageSource damage, ExplosionDamageCalculator calculator, double x, double y, double z, float power, boolean fire, Level.ExplosionInteraction interaction,
            net.minecraft.core.particles.ParticleOptions small, net.minecraft.core.particles.ParticleOptions large,
            net.minecraft.util.random.WeightedList<net.minecraft.core.particles.ExplosionParticleInfo> particles,
            net.minecraft.core.Holder<net.minecraft.sounds.SoundEvent> sound, CallbackInfo ci) {
        Region r = Phase.stop(Why.EXPLOSION);
        if (r == null) return;
        try {
            ci.cancel();
            ((ServerLevel) (Object) this).explode(source, damage, calculator, x, y, z, power, fire, interaction, small, large, particles, sound);
        } finally {
            r.leave();
        }
    }

    /** Dolphins and map makers. The search loads chunks anywhere and keeps what it finds in plain maps of the level. */
    @Inject(method = "findNearestMapStructure", at = @At("HEAD"))
    private void rustcore$structure(CallbackInfoReturnable<BlockPos> cir) {
        Phase.holdAll(Why.LOAD);
    }

    @Inject(method = "blockEvent", at = @At("HEAD"))
    private void rustcore$blockEvent(CallbackInfo ci) {
        Phase.hold(Why.BLOCK_EVENT);
    }

    @Inject(method = "addPlayer", at = @At("HEAD"))
    private void rustcore$addPlayer(CallbackInfo ci) {
        Phase.holdAll(Why.PLAYER);
    }
}
