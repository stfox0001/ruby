package rustcore.free;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.util.Locale;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;

/**
 * Opt-in in-game self-test commands (-Druby.free.selftest=on, free mode only) to exercise the region watchdog and crash isolation.
 * Each command arms a one-shot trap on the caller's region that fires on its next entity tick.
 */
public final class SelfTest {
    public static final boolean ON = Global.THREADS && "on".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.selftest"), "off").trim().toLowerCase(Locale.ROOT));
    static final int STALL = 1, THROW = 2, THROW_STOP = 3, ERROR = 4, THROW_TASK = 5;

    private SelfTest() {}

    public static void register(LiteralArgumentBuilder<CommandSourceStack> root) {
        if (!ON) return;
        root.then(Commands.literal("free").then(Commands.literal("stall").then(Commands.argument("ms", IntegerArgumentType.integer(1, 600_000))
            .executes(c -> arm(c.getSource(), STALL, IntegerArgumentType.getInteger(c, "ms"))))));
        root.then(Commands.literal("free").then(Commands.literal("throw").executes(c -> arm(c.getSource(), THROW, 0))));
        root.then(Commands.literal("free").then(Commands.literal("throwstop").executes(c -> arm(c.getSource(), THROW_STOP, 0))));
        root.then(Commands.literal("free").then(Commands.literal("throwtask").executes(c -> arm(c.getSource(), THROW_TASK, 0))));
        root.then(Commands.literal("free").then(Commands.literal("error").executes(c -> arm(c.getSource(), ERROR, 0))));
    }

    private static int arm(CommandSourceStack source, int kind, int ms) {
        FreeLevel fl = FreeLevel.of(source.getLevel());
        if (fl == null) {
            source.sendFailure(Component.literal("[ruby] this level has no free regions"));
            return 0;
        }
        net.minecraft.world.phys.Vec3 p = source.getPosition();
        RegionData d = fl.zoneAt((int) Math.floor(p.x), (int) Math.floor(p.z));
        if (d == fl.VOID) {
            source.sendFailure(Component.literal("[ruby] no region here (VOID)"));
            return 0;
        }
        d.trapMs = ms;
        d.trap = kind;
        String what = new String[] {"", "stall " + ms + " ms", "throw", "take the STOP and throw", "throw an OutOfMemoryError", "throw in a server task"}[kind];
        source.sendSuccess(() -> Component.literal("[ruby] selftest: " + d + " will " + what + " at its next entity"), true);
        return 1;
    }

    /** In the entity phase of a region tick, inside its unit, before an entity ticks. */
    static void trap(RegionData d, Entity e) {
        int kind = d.trap;
        if (kind == 0) return;
        d.trap = 0;
        switch (kind) {
            case STALL -> {
                long end = System.nanoTime() + d.trapMs * 1_000_000L;
                for (long left; (left = end - System.nanoTime()) > 0; ) java.util.concurrent.locks.LockSupport.parkNanos(left);
            }
            case THROW -> throw new IllegalStateException("ruby selftest: a throw in the tick of " + d + " before " + e);
            case THROW_STOP -> {
                Threads.stopAll("selftest");
                throw new IllegalStateException("ruby selftest: a throw holding the STOP in the tick of " + d + " before " + e);
            }
            case ERROR -> throw new OutOfMemoryError("ruby selftest: not a real OutOfMemoryError, in the tick of " + d);
            case THROW_TASK -> e.level().getServer().execute(() -> {
                throw new IllegalStateException("ruby selftest: a throw in a server task run by the tick of " + d + " before " + e);
            });
            default -> {}
        }
    }
}
