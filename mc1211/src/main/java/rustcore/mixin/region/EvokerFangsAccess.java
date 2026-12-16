package rustcore.mixin.region;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.EvokerFangs;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** As ProjectileAccess: getOwner fills this cache, which regions put back after reading the owner. */
@Mixin(EvokerFangs.class)
public interface EvokerFangsAccess {
    @Accessor("owner")
    LivingEntity rustcore$owner();

    @Accessor("owner")
    void rustcore$owner(LivingEntity owner);
}
