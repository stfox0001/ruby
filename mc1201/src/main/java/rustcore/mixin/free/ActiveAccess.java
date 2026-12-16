package rustcore.mixin.free;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Item 16: RegionTickList fills the inherited active map with a view of every listed entity, for mods that read it (rustcore.free.Listed). */
@Mixin(EntityTickList.class)
public interface ActiveAccess {
    @Accessor("active")
    void rustcore$setActive(Int2ObjectMap<Entity> active);
}
