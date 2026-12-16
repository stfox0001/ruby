package rustcore.loader.fabric;

import net.fabricmc.api.ModInitializer;
import rustcore.Mode;
import rustcore.RustCore;

/**
 * Entry point on Fabric. Needs only Fabric Loader, not Fabric API: the server events come from the mixins in rustcore.mixin.fabric.
 */
public final class RustCoreFabric implements ModInitializer {
    @Override
    public void onInitialize() {
        RustCore.LOG.info("[ruby] loaded on Fabric, mode {}", Mode.CURRENT);
        // With -Druby.scan=on on a dedicated server the mod scan starts now, beside the other mods' onInitialize.
    }
}
