package rustcore.mixin.free;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.Set;
import java.util.UUID;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Part 1e: the maps of the entity manager that region threads share get safe replacements (plan section 6, LEAF / safe map row). */
@Mixin(PersistentEntitySectionManager.class)
public interface EntityManagerAccess {
    @Accessor("knownUuids")
    Set<UUID> rustcore$knownUuids();

    @Mutable
    @Accessor("knownUuids")
    void rustcore$setKnownUuids(Set<UUID> set);

    @Accessor("chunkVisibility")
    Long2ObjectMap<?> rustcore$chunkVisibility();

    @Mutable
    @Accessor("chunkVisibility")
    void rustcore$setChunkVisibility(Long2ObjectMap<?> map);

    @Accessor("chunkLoadStatuses")
    Long2ObjectMap<?> rustcore$chunkLoadStatuses();

    @Mutable
    @Accessor("chunkLoadStatuses")
    void rustcore$setChunkLoadStatuses(Long2ObjectMap<?> map);

    @Accessor("visibleEntityStorage")
    EntityLookup<?> rustcore$lookup();

    @Accessor("sectionStorage")
    EntitySectionStorage<?> rustcore$sections();
}
