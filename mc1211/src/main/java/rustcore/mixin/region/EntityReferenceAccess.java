package rustcore.mixin.region;

import com.mojang.datafixers.util.Either;
import net.minecraft.world.entity.EntityReference;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The id or the found entity of a reference. Regions read an owner before the entity ticks and put this back (region.Regions.petOwner). */
@Mixin(EntityReference.class)
public interface EntityReferenceAccess {
    @Accessor("entity")
    Either<?, ?> rustcore$entity();

    @Accessor("entity")
    void rustcore$entity(Either<?, ?> entity);
}
