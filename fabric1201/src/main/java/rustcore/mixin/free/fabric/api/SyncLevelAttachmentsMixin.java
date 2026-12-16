package rustcore.mixin.free.fabric.api;

import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Free mode with Fabric API: the data attachments of a Level (AttachmentTargetsMixin's methods as merged into Level) get synchronized
 * on the Level. Attachments of entities, block entities and chunks stay as they are: each belongs to the region of its object. No
 * members: the mixin plugin sets the flag (rustcore.free.FabricApiSync). Priority 1100, after Fabric's mixin.
 */
@Mixin(value = Level.class, priority = 1100)
abstract class SyncLevelAttachmentsMixin {}
