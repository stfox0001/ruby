package rustcore.free;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.util.Locale;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;

/**
 * In-game proofs of WATCHDOG and ISOLATE, only with -Druby.free.selftest=on (off by default; part 1e only). The command arms a trap
 * in the region the caller stands in; that region's next entity phase springs it at its first entity:
 * <ul>
 * <li>{@code /rustcore free stall <ms>}: sleeps that long inside the unit (the region watchdog reports it after stallMs);
 * <li>{@code /rustcore free throw}: throws an IllegalStateException inside the unit (isolated with -Druby.isolate=on);
 * <li>{@code /rustcore free throwstop}: takes the STOP (as a command does), then throws (never isolated: normal crash);
 * <li>{@code /rustcore free throwtask}: a server task (server.execute, run at once under a STOP taken for it alone) throws (never
 * isolated: normal crash, although that STOP is given back before the unit ends);
 * <li>{@code /rustcore free error}: throws an OutOfMemoryError (not a real one; never isolated: normal crash).
 * </ul>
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
