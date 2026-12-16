package rustcore.mixin.free;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ServerLevel.class)
public interface FreeServerLevelAccess {
    @Mutable
    @Accessor("blockTicks")
    void rustcore$setBlockTicks(LevelTicks<Block> ticks);

    @Mutable
    @Accessor("fluidTicks")
    void rustcore$setFluidTicks(LevelTicks<Fluid> ticks);

    @Mutable
    @Accessor("entityTickList")
    void rustcore$setTickList(EntityTickList list);

    @Accessor("entityTickList")
    EntityTickList rustcore$tickList();

    /** The late install of free regions (rustcore.free.LateStart) moves the waiting block events into the regions. */
    @Accessor("blockEvents")
    it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet<BlockEventData> rustcore$blockEvents();

    /** A3: only for rustcore.free.SpawnAudit, which reads from this invoker the running name of isNaturalSpawningAllowed(ChunkPos). */
    @Invoker("isNaturalSpawningAllowed")
    boolean rustcore$naturalSpawningAllowed(net.minecraft.world.level.ChunkPos pos);

    @Accessor("entityManager")
    PersistentEntitySectionManager<Entity> rustcore$entityManager();

    @Accessor("navigatingMobs")
    java.util.Set<net.minecraft.world.entity.Mob> rustcore$navigatingMobs();

    @Mutable
    @Accessor("navigatingMobs")
    void rustcore$setNavigatingMobs(java.util.Set<net.minecraft.world.entity.Mob> set);

    /** Raw: Int2ObjectMap of EnderDragonPart in vanilla, of PartEntity on Forge. */
    @Accessor("dragonParts")
    it.unimi.dsi.fastutil.ints.Int2ObjectMap rustcore$dragonParts();

    @Mutable
    @Accessor("dragonParts")
    void rustcore$setDragonParts(it.unimi.dsi.fastutil.ints.Int2ObjectMap map);

    @Invoker("doBlockEvent")
    boolean rustcore$doBlockEvent(BlockEventData event);
}
