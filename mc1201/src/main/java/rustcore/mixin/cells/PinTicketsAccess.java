package rustcore.mixin.cells;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.Ticket;
import net.minecraft.util.SortedArraySet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Pinning for the cells (rustcore.Pinned): every ticket by chunk, for the chunks that tickets force. */
@Mixin(DistanceManager.class)
public interface PinTicketsAccess {
    @Accessor("tickets")
    Long2ObjectOpenHashMap<SortedArraySet<Ticket<?>>> rustcore$pinTickets();
}
