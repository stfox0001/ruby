package rustcore.mixin.region;

import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.AreaEffectCloud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Preserve the reference cache around a region ownership probe. */
@Mixin(AreaEffectCloud.class)
public interface AreaEffectCloudAccess {
    @Accessor("owner")
    EntityReference<LivingEntity> rustcore$owner();
}
