package rustcore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/** Fixed at startup, because shadow mode needs extra mixins. */
public enum Mode {
    /** Original behaviour, only timed. */
    OFF,
    /** Skips settled fluid ticks, tested in Java. */
    JAVA,
    /** Skips settled fluid ticks, tested in Rust. */
    RUST,
    /** Skips nothing. Runs every original tick and checks both tests against it. */
    SHADOW;

    /** -Druby.mode=... wins over config/ruby.properties. */
    public static final Mode CURRENT = read();

    /**
     * The mode of one feature (fluid, crowd, path, terrain, steps): -Druby.<feature>=off|java|rust, to compare Rust and Java one feature
     * at a time. It can only lower the feature below -Druby.mode (rust to java or off), never raise it, and shadow ignores it.
     */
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

    /**
     * shadow is a developer check (both the original and the Rust result are computed and compared) and only -Druby.mode=shadow starts it.
     * The mode file offers off, java and rust; a file that says shadow (older versions wrote mode=shadow as their default) runs rust and is
     * rewritten to mode=rust once, with one line in the log.
     */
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
     * The game folder, read when the mixin plugin loads this (no game or loader class may be named here): Forge FMLPaths.GAMEDIR, Fabric
     * FabricLoader.getGameDir, through reflection. A client launcher may start the game in another working directory than its game folder.
     * Falls back to the working directory, as before, when neither answers.
     */
    static Path gameDir() {
        ClassLoader l = Mode.class.getClassLoader();
        try {
            Class<?> c = Class.forName("net.minecraftforge.fml.loading.FMLPaths", true, l);
            for (Object e : c.getEnumConstants()) {
                if (((Enum<?>) e).name().equals("GAMEDIR") && c.getMethod("get").invoke(e) instanceof Path p) return p;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // not Forge
        }
        try {
            Class<?> c = Class.forName("net.fabricmc.loader.api.FabricLoader", true, l);
            Object loader = c.getMethod("getInstance").invoke(null);
            if (c.getMethod("getGameDir").invoke(loader) instanceof Path p) return p;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // not Fabric
        }
        return Path.of("");
    }
}
