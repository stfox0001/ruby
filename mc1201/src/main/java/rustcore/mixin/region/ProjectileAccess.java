package rustcore.mixin.region;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Projectile;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Regions read the owner before the entity ticks and put this cache back, so its own tick looks the owner up as in vanilla. */
@Mixin(Projectile.class)
public interface ProjectileAccess {
    @Accessor("cachedOwner")
    Entity rustcore$cachedOwner();

    @Accessor("cachedOwner")
    void rustcore$cachedOwner(Entity owner);
}
