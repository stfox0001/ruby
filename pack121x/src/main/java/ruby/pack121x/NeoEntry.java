package ruby.pack121x;

import net.neoforged.fml.common.Mod;

@Mod("ruby")
public final class NeoEntry {
    public NeoEntry() {
        String tag = NeoVersion.TAG;
        NeoMixinGate.requireReady(tag);
        String name = "rustcore." + tag + ".loader.forge.RustCoreForge";
        try {
            Class.forName(name, true, NeoEntry.class.getClassLoader()).getConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Ruby: could not initialize " + name, e);
        }
    }
}
