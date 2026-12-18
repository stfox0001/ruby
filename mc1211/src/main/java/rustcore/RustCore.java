package rustcore;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.util.Locale;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import rustcore.region.Phase;

/** Loader-agnostic server lifecycle hooks called from Forge events or Fabric mixins. */
public final class RustCore {
    public static final Logger LOG = LoggerFactory.getLogger("ruby");

    private RustCore() {}

    /** Called on the Server thread before levels load. */
    public static void start() {
        RubyProperties.warnLegacy(LOG::warn);
        SettledFluids.start(Thread.currentThread());
        Crowd.start(Thread.currentThread());
        PathSearch.start(Thread.currentThread());
        Terrain.start();
        Steps.use(Mode.feature("steps"));
        Phase.start();
    }

    public static void started(MinecraftServer server) {
        rustcore.free.RuntimeDetect.onServerStarted(server);
    }

    /** Registers /ruby runtime control and diagnostic commands. */
    public static void commands(CommandDispatcher<CommandSourceStack> dispatcher) {
        var root = Commands.literal("ruby").requires(Commands.hasPermission(Commands.LEVEL_OWNERS));
        for (Mode mode : Mode.values()) {
            root.then(Commands.literal("crowd").then(Commands.literal(mode.name().toLowerCase(Locale.ROOT)).executes(c -> Crowd.use(mode))));
            if (mode != Mode.JAVA) root.then(Commands.literal("path").then(Commands.literal(mode.name().toLowerCase(Locale.ROOT)).executes(c -> PathSearch.use(mode))));
            if (mode != Mode.JAVA) root.then(Commands.literal("terrain").then(Commands.literal(mode.name().toLowerCase(Locale.ROOT)).executes(c -> Terrain.use(mode))));
            if (mode == Mode.OFF || mode == Mode.RUST) root.then(Commands.literal("steps").then(Commands.literal(mode.name().toLowerCase(Locale.ROOT)).executes(c -> Steps.use(mode))));
        }
        for (Phase.Mode mode : Phase.Mode.values()) root.then(Commands.literal("region").then(Commands.literal(mode.name().toLowerCase(Locale.ROOT)).executes(c -> Phase.ask(mode, c.getSource()))));
        root.then(Commands.literal("region").then(Commands.literal("status").executes(c -> Phase.status(c.getSource()))));
        root.then(Commands.literal("cells").then(Commands.literal("census").then(Commands.argument("name", StringArgumentType.word())
            .executes(c -> census(c.getSource(), StringArgumentType.getString(c, "name"), false)))));
        root.then(Commands.literal("cells").then(Commands.literal("compare").then(Commands.argument("name", StringArgumentType.word())
            .executes(c -> census(c.getSource(), StringArgumentType.getString(c, "name"), true)))));
        root.then(Commands.literal("cells").then(Commands.literal("dump").then(Commands.argument("name", StringArgumentType.word())
            .executes(c -> {
                rustcore.cells.Cells.dump(StringArgumentType.getString(c, "name"));
                return 1;
            }))));
        root.then(Commands.literal("cells").then(Commands.literal("status").executes(c -> {
            LOG.info(rustcore.cells.Cells.last());
            return 1;
        })));
        if (rustcore.free.Free.ON) rustcore.free.SelfTest.register(root);
        root.then(Commands.literal("report").executes(c -> rustcore.free.RuntimeDetect.zipReportsCommand(c.getSource())));
        var ruby = dispatcher.register(root);
        // The old name stays as an alias, so scripts and test harnesses that send /rustcore keep working.
        dispatcher.register(Commands.literal("rustcore").requires(Commands.hasPermission(Commands.LEVEL_OWNERS)).redirect(ruby));
    }

    private static int census(net.minecraft.commands.CommandSourceStack source, String name, boolean compare) {
        for (String line : rustcore.cells.Census.take(source.getServer(), name, compare)) {
            LOG.info(line);
            source.sendSuccess(() -> net.minecraft.network.chat.Component.literal(line), false);
        }
        return 1;
    }

    public static void tags() {
        // Tables belong to the server thread; ignore client-thread tag updates in singleplayer.
        if (PathSearch.otherThread()) {
            if (Platform.get().dedicatedServer()) LOG.warn("[ruby] tags changed on thread {} while the server runs; tables not cleared", Thread.currentThread().getName());
            else LOG.debug("[ruby] tags changed on thread {} while the server runs; tables not cleared", Thread.currentThread().getName());
            return;
        }
        SettledFluids.tagsChanged();
        PathSearch.tagsChanged();
    }

    public static void tick(MinecraftServer server) {
        SettledFluids.report(false);
        Crowd.report(false);
        PathSearch.tick();
        if (!Platform.get().dedicatedServer()) PathSearch.lanCheck(server);
        Terrain.report(false);
        Phase.tick(server);
    }

    public static void stop() {
        rustcore.free.RuntimeDetect.flush();
        Phase.stop();
        SettledFluids.report(true);
        Crowd.report(true);
        Crowd.stop();
        PathSearch.report(true);
        PathSearch.stop();
        Terrain.report(true);
        Terrain.stop();
    }
}
