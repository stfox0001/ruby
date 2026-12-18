package rustcore.mixin.free;

import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import rustcore.free.PlayerZoneAccess;

/** A single volatile immutable value can be read by the server thread or any region thread. */
@Mixin(ServerPlayer.class)
abstract class PlayerZoneMixin implements PlayerZoneAccess {
    @Unique
    private volatile PlayerZoneAccess.Entry rustcore$playerZone;

    @Override
    public PlayerZoneAccess.Entry rustcore$playerZone() {
        return rustcore$playerZone;
    }

    @Override
    public void rustcore$playerZone(PlayerZoneAccess.Entry entry) {
        rustcore$playerZone = entry;
    }
}
