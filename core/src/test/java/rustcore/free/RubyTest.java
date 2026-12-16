package rustcore.free;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Properties;
import rustcore.RubyPaths;
import rustcore.RubyProperties;
import static rustcore.free.ModelTest.check;

final class RubyTest {
    static void run() throws Exception {
        Properties saved = System.getProperties();
        String name = "ruby.free.threads", old = "rustcore" + ".free.threads";
        var messages = new ArrayList<String>();
        try {
            System.setProperties((Properties) saved.clone());
            System.clearProperty(name);
            System.setProperty(old, "12");
            check(Integer.getInteger(RubyProperties.key(name), 14) == 12, "legacy only");
            System.setProperty("rustcore" + ".scan", "on");
            RubyProperties.warnLegacy(messages::add);
            check(messages.size() == 1 && messages.get(0).contains(old + " -> -D" + name)
                    && messages.get(0).contains("-> -Druby.scan"), "one combined migration warning");
            System.setProperty(name, "8");
            check(Integer.getInteger(RubyProperties.key(name), 14) == 8, "new wins");
            System.clearProperty("rustcore" + ".scan");
            RubyProperties.warnLegacy(messages::add);
            check(messages.size() == 1, "shadowed option does not warn");
            System.clearProperty(old);
            check(Integer.getInteger(RubyProperties.key(name), 14) == 8, "new only");
            System.clearProperty(name);
            check(Integer.getInteger(RubyProperties.key(name), 14) == 14, "unchanged default");
        } finally {
            System.setProperties(saved);
        }

        Path game = Files.createTempDirectory(Path.of("."), "ruby-paths-");
        Path config = Files.createDirectory(game.resolve("config"));
        Path current = config.resolve("ruby"), legacy = config.resolve("rustcore");
        Path reports = game.resolve("ruby-scan"), oldReports = game.resolve("rustcore-scan");
        try {
            check(RubyPaths.config(game).equals(current) && RubyPaths.reports(game).equals(reports), "fresh paths");
            Files.createDirectory(legacy);
            Files.createDirectory(oldReports);
            check(RubyPaths.config(game).equals(legacy) && RubyPaths.reports(game).equals(oldReports), "legacy paths");
            Files.createDirectory(current);
            Files.createDirectory(reports);
            check(RubyPaths.config(game).equals(current) && RubyPaths.reports(game).equals(reports), "new paths win");
        } finally {
            for (Path p : new Path[]{reports, oldReports, current, legacy, config, game}) Files.deleteIfExists(p);
        }
    }
}
