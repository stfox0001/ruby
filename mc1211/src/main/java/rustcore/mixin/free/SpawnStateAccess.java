package rustcore.mixin.free;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** R1 (rustcore.free.FreeLevel.spawnStateTotal): the counts of a level's total mob cap state, summed from its regions' states. */
@Mixin(NaturalSpawner.SpawnState.class)
public interface SpawnStateAccess {
    @Accessor("mobCategoryCounts")
    Object2IntOpenHashMap<MobCategory> rustcore$counts();
}
