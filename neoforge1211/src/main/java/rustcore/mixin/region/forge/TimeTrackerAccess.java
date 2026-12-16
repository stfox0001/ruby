package rustcore.mixin.region.forge;

import net.neoforged.neoforge.server.timings.TimeTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = TimeTracker.class, remap = false)
public interface TimeTrackerAccess {
    @Accessor(value = "enabled", remap = false)
    boolean rustcore$enabled();
}
