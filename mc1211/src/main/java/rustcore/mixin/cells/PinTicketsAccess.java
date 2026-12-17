package rustcore.mixin.cells;

import net.minecraft.server.level.DistanceManager;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Pinning for the cells (rustcore.Pinned): every ticket by chunk, for the chunks that tickets force. */
@Mixin(DistanceManager.class)
public interface PinTicketsAccess {
    @Accessor("ticketStorage")
    TicketStorage rustcore$pinStorage();
}
