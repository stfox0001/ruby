package ruby.pack120x;

final class ForgeVersion {
    private ForgeVersion() {}

    private static final class Selected {
        static final String TAG = read();
    }

    static String tag() {
        return Selected.TAG;
    }

    private static String read() {
        try {
            Class<?> fml = Class.forName("net.minecraftforge.fml.loading.FMLLoader");
            Object info = fml.getMethod("versionInfo").invoke(null);
            if (info == null) throw new IllegalStateException("Ruby: Forge version info is not initialized");
            String mc = (String) info.getClass().getMethod("mcVersion").invoke(info);
            String forge = (String) info.getClass().getMethod("forgeVersion").invoke(info);
            int major = Integer.parseInt(forge.split("[.]", 2)[0]);
            if ("1.20".equals(mc) && major == 46 || "1.20.1".equals(mc) && major == 47) return "forge1201";
            if ("1.20.2".equals(mc) && major == 48) return "forge1202";
            if (("1.20.3".equals(mc) || "1.20.4".equals(mc)) && major == 49) return "forge1204";
            if ("1.20.6".equals(mc) && major == 50) return "forge1206";
            throw new IllegalStateException("Ruby: unsupported Minecraft/Forge pair " + mc + "/" + forge);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Ruby: cannot read the FML version before mixin preparation", e);
        }
    }
}
