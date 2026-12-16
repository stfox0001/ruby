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
    // 1.21: updateRegistryTags() takes no argument; a private static overload of the same name must not match.
    @Inject(method = "updateRegistryTags()V", at = @At("TAIL"))
    private void rustcore$tags(CallbackInfo ci) {
        RustCore.tags();
    }
}
