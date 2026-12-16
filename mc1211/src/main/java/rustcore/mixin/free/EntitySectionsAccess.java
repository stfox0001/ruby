package rustcore.mixin.free;

import it.unimi.dsi.fastutil.longs.Long2ObjectFunction;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongSortedSet;
import net.minecraft.world.level.entity.EntitySectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EntitySectionStorage.class)
public interface EntitySectionsAccess {
    @Accessor("sections")
    Long2ObjectMap<?> rustcore$sections();

    @Mutable
    @Accessor("sections")
    void rustcore$setSections(Long2ObjectMap<?> map);

    @Accessor("sectionIds")
    LongSortedSet rustcore$sectionIds();

    @Mutable
    @Accessor("sectionIds")
    void rustcore$setSectionIds(LongSortedSet set);

    @Mutable
    @Accessor("intialSectionVisibility")
    void rustcore$setVisibility(Long2ObjectFunction<?> visibility);
}
