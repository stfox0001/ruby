package rustcore.mixin.region;

import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.EvokerFangs;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Preserve the reference cache around a region ownership probe. */
@Mixin(EvokerFangs.class)
public interface EvokerFangsAccess {
    @Accessor("owner")
    EntityReference<LivingEntity> rustcore$owner();
}
