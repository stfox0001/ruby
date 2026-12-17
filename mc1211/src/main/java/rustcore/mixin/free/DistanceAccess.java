package rustcore.mixin.free;

import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(DistanceManager.class)
public interface DistanceAccess {
    @Accessor("simulationChunkTracker")
    SimulationChunkTracker rustcore$tickingTracker();

    @Accessor("ticketStorage")
    net.minecraft.world.level.TicketStorage rustcore$storage();

    /** A3: FreeLevel.eligible's pre-filter; rustcore.free.SpawnAudit checks that anyPlayerCloseEnoughForSpawning tests it first. */
    @org.spongepowered.asm.mixin.gen.Invoker("hasPlayersNearby")
    net.minecraft.util.TriState rustcore$hasPlayersNearby(long chunk);

    @Accessor("playersPerChunk")
    it.unimi.dsi.fastutil.longs.Long2ObjectMap<it.unimi.dsi.fastutil.objects.ObjectSet<net.minecraft.server.level.ServerPlayer>> rustcore$playersPerChunk();
}
