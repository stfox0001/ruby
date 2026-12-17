package rustcore.mixin.region;

import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Projectile;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Preserve the reference cache around a region ownership probe. */
@Mixin(Projectile.class)
public interface ProjectileAccess {
    @Accessor("owner")
    EntityReference<Entity> rustcore$owner();
}
