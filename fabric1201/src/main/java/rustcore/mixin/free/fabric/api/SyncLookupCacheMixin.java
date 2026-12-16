package rustcore.mixin.free.fabric.api;

import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Free mode with Fabric API: the block API caches of a level (fabric_registerCache, fabric_invalidateCache, merged into ServerLevel by
 * Fabric's lookup ServerWorldMixin) get synchronized on the ServerLevel. No members: the mixin plugin sets the flag
 * (rustcore.free.FabricApiSync). Priority 1100, after Fabric's mixin, so the methods are there.
 */
@Mixin(value = ServerLevel.class, priority = 1100)
abstract class SyncLookupCacheMixin {}
