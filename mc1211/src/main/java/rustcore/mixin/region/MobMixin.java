package rustcore.mixin.region;

import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Fox;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.entity.monster.ZombifiedPiglin;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Every original class with an own version, since some change the mob before they call the one above (Forge's EnderMan calls it last). */
@Mixin({Mob.class, Fox.class, Creeper.class, EnderMan.class, ZombifiedPiglin.class})
abstract class MobMixin {
    @Inject(method = "setTarget(Lnet/minecraft/world/entity/LivingEntity;)V", at = @At("HEAD"))
    private void rustcore$target(CallbackInfo ci) {
        Phase.change(Why.TARGET, (Mob) (Object) this);
    }
}
