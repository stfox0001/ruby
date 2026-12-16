package rustcore.mixin.fabric;

import net.minecraft.core.RegistryAccess;
import net.minecraft.server.ReloadableServerResources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.RustCore;

/** Fabric: Forge's TagsUpdatedEvent on the server, which Forge sends at the end of updateRegistryTags. */
@Mixin(ReloadableServerResources.class)
abstract class TagsMixin {
    @Inject(method = "updateRegistryTags", at = @At("TAIL"))
    private void rustcore$tags(RegistryAccess access, CallbackInfo ci) {
        RustCore.tags();
    }
}
