package rustcore.mixin.region;

import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import rustcore.region.Tracked;

/** The flag behind Platform.isAddedToWorld on both loaders. */
@Mixin(Entity.class)
abstract class TrackedMixin implements Tracked {
    @Unique
    private boolean rustcore$tracked;

    @Override
    public boolean rustcore$tracked() {
        return rustcore$tracked;
    }

    @Override
    public void rustcore$setTracked(boolean tracked) {
        rustcore$tracked = tracked;
    }
}
