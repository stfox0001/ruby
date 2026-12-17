package rustcore.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.Ticket;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Pinning for the cells (rustcore.Pinned): every ticket by chunk, for the chunks that tickets force. */
@Mixin(net.minecraft.world.level.TicketStorage.class)
public interface TicketAccess {
    @Accessor("tickets")
    Long2ObjectOpenHashMap<List<Ticket>> rustcore$pinTickets();
}
