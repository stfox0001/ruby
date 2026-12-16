package rustcore;

import java.nio.file.Files;
import java.nio.file.Path;

/** Use one directory for both reads and writes, so newly written files never hide existing settings. */
public final class RubyPaths {
    private RubyPaths() {}

    private static Path prefer(Path parent, String suffix) {
        Path current = parent.resolve("ruby" + suffix);
        Path legacy = parent.resolve("rustcore" + suffix);
        return Files.notExists(current) && Files.exists(legacy) ? legacy : current;
    }

    public static Path config(Path game) {
        return prefer(game.resolve("config"), "");
    }

    public static Path reports(Path game) {
        return prefer(game, "-scan");
    }

    /** Runtime compatibility reports directory: <gameDir>/ruby-reports. */
    public static Path detectReports(Path game) {
        return game.resolve("ruby-reports");
    }

    static Path mode(Path game) {
        return prefer(game.resolve("config"), ".properties");
    }
}
