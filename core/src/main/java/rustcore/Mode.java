package rustcore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/** Fixed at startup, because shadow mode needs extra mixins. */
public enum Mode {
    OFF,
    JAVA,
    RUST,
    SHADOW;

    public static final Mode CURRENT = read();

    public static Mode feature(String name) {
        String value = System.getProperty(rustcore.RubyProperties.key("ruby." + name));
        if (value == null || CURRENT == SHADOW) return CURRENT;
        try {
            Mode m = valueOf(value.trim().toUpperCase(Locale.ROOT));
            return m == SHADOW || m.ordinal() > CURRENT.ordinal() ? CURRENT : m;
        } catch (IllegalArgumentException e) {
            System.err.println("[ruby] unknown -Druby." + name + ", using " + CURRENT.name().toLowerCase(Locale.ROOT) + ": " + value);
            return CURRENT;
        }
    }

    private static Mode read() {
        String value = System.getProperty(rustcore.RubyProperties.key("ruby.mode"));
        if (value != null) {
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                System.err.println("[ruby] unknown -Druby.mode, using rust: " + value);
                return RUST;
            }
        }
        Path file = RubyPaths.mode(gameDir());
        try {
            if (Files.exists(file)) {
                Properties p = new Properties();
                try (var in = Files.newBufferedReader(file)) {
                    p.load(in);
                }
                String v = p.getProperty("mode");
                Mode m = v == null ? RUST : valueOf(v.trim().toUpperCase(Locale.ROOT));
                if (m != SHADOW) return m;
                Files.writeString(file, DEFAULT_FILE);
                System.err.println("[ruby] " + file + " said mode=shadow (the old default, a developer check that does every job twice); now mode=rust");
                return RUST;
            }
            Files.createDirectories(file.getParent());
            Files.writeString(file, DEFAULT_FILE);
            return RUST;
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("[ruby] cannot read the mode, using rust: " + e);
            return RUST;
        }
    }

    private static final String DEFAULT_FILE = "# off, java or rust (rust is the fastest)\nmode=rust\n";

    /**
     * The game folder, read when the mixin plugin loads this (no game or loader class may be named here): NeoForge FMLLoader, Fabric
     * FabricLoader.getGameDir, through reflection. A client launcher may start the game in another working directory than its game folder.
     * Falls back to the working directory, as before, when neither answers.
     */
    static Path gameDir() {
        ClassLoader l = Mode.class.getClassLoader();
        try {
            Class<?> c = Class.forName("net.neoforged.fml.loading.FMLLoader", true, l);
            Object current = c.getMethod("getCurrent").invoke(null);
            if (c.getMethod("getGameDir").invoke(current) instanceof Path p) return p;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // not NeoForge
        }
        try {
            Class<?> c = Class.forName("net.fabricmc.loader.api.FabricLoader", true, l);
            Object loader = c.getMethod("getInstance").invoke(null);
            if (c.getMethod("getGameDir").invoke(loader) instanceof Path p) return p;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        }
        return Path.of("");
    }
}
