package rustcore.mixin.free;

import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.TickingTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(DistanceManager.class)
public interface DistanceAccess {
    @org.spongepowered.asm.mixin.gen.Invoker("purgeStaleTickets")
    void rustcore$purgeStaleTickets();

    @Accessor("tickingTicketsTracker")
    TickingTracker rustcore$tickingTracker();

    /** The chunks with players that naturalSpawnChunkCounter counts from (each chunk within 8 of one counts once). */
    /** Pinning: every ticket by chunk, for the chunks that tickets force (rustcore.Pinned). */
    @Accessor("tickets")
    it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<net.minecraft.util.SortedArraySet<net.minecraft.server.level.Ticket<?>>> rustcore$tickets();

    /** A3: FreeLevel.eligible's pre-filter; rustcore.free.SpawnAudit checks that anyPlayerCloseEnoughForSpawning tests it first. */
    @org.spongepowered.asm.mixin.gen.Invoker("hasPlayersNearby")
    boolean rustcore$hasPlayersNearby(long chunk);

    @Accessor("playersPerChunk")
    it.unimi.dsi.fastutil.longs.Long2ObjectMap<it.unimi.dsi.fastutil.objects.ObjectSet<net.minecraft.server.level.ServerPlayer>> rustcore$playersPerChunk();
}
