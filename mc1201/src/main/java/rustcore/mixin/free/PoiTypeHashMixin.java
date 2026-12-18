package rustcore.mixin.free;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Hashes standalone POI type holders by resource key instead of identity hash so POI set iteration
 * order (and thus AcquirePoi RNG draws) stays deterministic across runs and pool threads.
 * Only affects holders whose key is fixed at creation; intrusive holders keep identity hashing. */
@Mixin(Holder.Reference.class)
abstract class PoiTypeHashMixin<T> {
    @Shadow
    private ResourceKey<T> key;

    @Override
    public int hashCode() {
        ResourceKey<T> k = key;
        if (k != null && k.isFor(Registries.POINT_OF_INTEREST_TYPE)) return k.location().hashCode() * 31 + 0x504F49;
        return System.identityHashCode(this);
    }
}
