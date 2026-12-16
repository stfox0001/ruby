package rustcore.mixin.region;

import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ServerLevel.class)
public interface ServerLevelAccess {
    @Accessor("entityManager")
    PersistentEntitySectionManager<Entity> rustcore$manager();

    @Accessor("entityTickList")
    EntityTickList rustcore$tickList();

    @Accessor("navigatingMobs")
    Set<Mob> rustcore$navigating();
}
