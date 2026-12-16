package rustcore.mixin.free.fabric.api;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/**
 * Free mode with Fabric API: the static map of container wrappers (of) gets synchronized. No members: the mixin plugin sets the flag
 * (rustcore.free.FabricApiSync). Without that Fabric API module the target is absent (@Pseudo).
 */
@Pseudo
@Mixin(targets = "net.fabricmc.fabric.impl.transfer.item.InventoryStorageImpl", remap = false)
abstract class SyncInventoryStorageMixin {}
