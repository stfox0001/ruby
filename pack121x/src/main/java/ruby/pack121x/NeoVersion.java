package ruby.pack121x;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.spongepowered.asm.service.MixinService;

final class NeoVersion {
    static final String TAG = select();

    private NeoVersion() {}

    private static Object info() throws ReflectiveOperationException {
        Class<?> loader = Class.forName("net.neoforged.fml.loading.FMLLoader");
        try {
            // FML 4.0 through 10.0 expose this public static accessor.
            return loader.getMethod("versionInfo").invoke(null);
        } catch (NoSuchMethodException newerApi) {
            Object current = loader.getMethod("getCurrent").invoke(null);
            return loader.getMethod("getVersionInfo").invoke(current);
        }
    }

    private static String select() {
        String resource = "META-INF/ruby/versions.tsv";
        try (var in = MixinService.getService().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("Ruby: missing " + resource);
            Object version = info();
            if (version == null) throw new IllegalStateException("Ruby: FML version info not initialized");
            String mc = (String) version.getClass().getMethod("mcVersion").invoke(version);
            String neo = (String) version.getClass().getMethod("neoForgeVersion").invoke(version);
            if (mc == null || neo == null) throw new IllegalStateException("Ruby: incomplete FML version");
            String chosen = null;
            for (String row : new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList()) {
                String[] fields = row.split("\t", -1);
                if (fields.length != 3 || !fields[2].matches("neoforge[0-9]+"))
                    throw new IllegalStateException("Ruby: malformed " + resource);
                if (!fields[0].equals(mc)) continue;
                if (chosen != null || !(neo.equals(fields[1]) || neo.startsWith(fields[1] + ".")))
                    throw new IllegalStateException("Ruby: inconsistent Minecraft/NeoForge pair " + mc + "/" + neo);
                chosen = fields[2];
            }
            if (chosen == null)
                throw new IllegalStateException("Ruby: no packaged copy for Minecraft/NeoForge " + mc + "/" + neo);
            return chosen;
        } catch (IOException | ReflectiveOperationException e) {
            throw new IllegalStateException("Ruby: cannot select a copy before mixin preparation", e);
        }
    }
}
