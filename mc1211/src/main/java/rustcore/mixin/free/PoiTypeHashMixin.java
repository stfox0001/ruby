package rustcore.mixin.free;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Free mode: a POI type holder hashes by its key, not by its identity. Holder.Reference keeps Object.hashCode, and HotSpot makes an
 * identity hash lazily, from a sequence of the thread that asks first, at whatever point of that thread's life it asks. The POI type
 * holders are first hashed in play (PoiSection.byType, the Pair&lt;Holder, BlockPos&gt; set of AcquirePoi), so their hashes, and with
 * them the iteration order of those sets, change from run to run (the original game too: two runs of a villager breeder part at tick 172),
 * and with regions on pool threads they change sooner. AcquirePoi gives each POI of a failed search a JitteredLinearRetry drawn from
 * level.random in the order of that set, so the order decides which villager claims which bed or job site. Hashed by key the order is
 * the same in every run. Only stand-alone holders of the POI type registry: their key is set when they are made and never changes, so
 * the hash of one holder never changes either (intrusive holders get their key later and keep the identity hash).
 *
 * <p>Fabric only. NeoForge patches Holder.Reference.hashCode to the hash of the key, so that a DeferredHolder and the registry's own
 * holder find each other in a map; this override hid that, and every attribute a mod registers was missing (1.0.0 and 1.0.1).
 */
@Mixin(Holder.Reference.class)
abstract class PoiTypeHashMixin<T> {
    @Shadow
    private ResourceKey<T> key;

    @Override
    public int hashCode() {
        ResourceKey<T> k = key;
        if (k != null && k.isFor(Registries.POINT_OF_INTEREST_TYPE)) return k.identifier().hashCode() * 31 + 0x504F49;
        return System.identityHashCode(this);
    }
}
