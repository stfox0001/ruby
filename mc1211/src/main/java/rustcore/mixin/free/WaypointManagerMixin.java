package rustcore.mixin.free;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import net.minecraft.server.waypoints.ServerWaypointManager;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Plugin protects the manager. A command may continue iterating after its monitor is released. */
@Mixin(ServerWaypointManager.class)
abstract class WaypointManagerMixin {
    @Inject(method = "transmitters", at = @At("RETURN"), cancellable = true, require = 1)
    private void rustcore$waypointView(CallbackInfoReturnable<Set<WaypointTransmitter>> cir) {
        cir.setReturnValue(Collections.unmodifiableSet(new LinkedHashSet<>(cir.getReturnValue())));
    }
}
