package ruby.pack120x;

import net.minecraftforge.fml.common.Mod;

@Mod("ruby")
public final class ForgeEntry {
    public ForgeEntry() {
        String tag = ForgeVersion.tag();
        ForgeMixinGate.requireReady(tag);
        String entry = "rustcore." + tag + ".loader.forge.RustCoreForge";
        try {
            Class.forName(entry, true, ForgeEntry.class.getClassLoader()).getConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Ruby: could not initialize " + entry, e);
        }
    }
}
