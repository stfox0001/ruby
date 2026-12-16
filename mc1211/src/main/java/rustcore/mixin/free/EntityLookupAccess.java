package rustcore.mixin.free;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.world.level.entity.EntityLookup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EntityLookup.class)
public interface EntityLookupAccess {
    @Accessor("byId")
    Int2ObjectMap<?> rustcore$byId();

    @Mutable
    @Accessor("byId")
    void rustcore$setById(Int2ObjectMap<?> map);

    @Accessor("byUuid")
    Map<UUID, ?> rustcore$byUuid();

    @Mutable
    @Accessor("byUuid")
    void rustcore$setByUuid(Map<UUID, ?> map);
}
