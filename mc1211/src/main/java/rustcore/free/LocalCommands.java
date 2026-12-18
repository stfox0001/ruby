package rustcore.free;

import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.CommandContextBuilder;
import com.mojang.brigadier.context.ParsedArgument;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.core.BlockPos;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.CommandBlock;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Allows silent /setblock and /summon commands targeting the current region's own land to run without a global STOP.
 * Also defers unconditional impulse command blocks to the global window (except in lockstep). */
public final class LocalCommands {
    public static final boolean ON = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.localCommands")));
    public static final AtomicLong local = new AtomicLong();

    public static final boolean IN_WINDOW = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.commandBlocksInWindow")));
    public static final AtomicLong windowed = new AtomicLong(), kept = new AtomicLong();

    private LocalCommands() {}

    /** Defers unconditional impulse command blocks from region ticks to the next global window (off in lockstep).
     * Skips execution if the chunk unloads or the block/command changes before the window; returns true if queued. */
    public static boolean later(ServerLevel level, BlockPos pos) {
        if (!IN_WINDOW || Lockstep.on() || !(Thread.currentThread() instanceof RegionThread)) return false;
        Global g = Global.current();
        if (g == null) return false;
        BlockPos at = pos.immutable();
        if (!(level.getBlockEntity(at) instanceof CommandBlockEntity block) || block.getMode() != CommandBlockEntity.Mode.REDSTONE
                || level.getBlockState(at).getValue(CommandBlock.CONDITIONAL)) {
            kept.incrementAndGet();
            return false;
        }
        String command = block.getCommandBlock().getCommand();
        g.queue.add(new TickTask(g.server.getTickCount(), () -> {
            if (level.getChunkSource().getChunkNow(at.getX() >> 4, at.getZ() >> 4) == null || level.getBlockEntity(at) != block
                || !command.equals(block.getCommandBlock().getCommand())) return;
            BlockState now = level.getBlockState(at);
            if (now.getBlock() instanceof CommandBlock && block.getMode() == CommandBlockEntity.Mode.REDSTONE
                    && !now.getValue(CommandBlock.CONDITIONAL)) now.tick(level, at, level.random);
        }));
        windowed.incrementAndGet();
        return true;
    }

    /** Returns null if the parsed command can run concurrently in the current region, else the reason it needs STOP. */
    public static String whyStop(ParseResults<CommandSourceStack> parse) {
        if (!(Thread.currentThread() instanceof RegionThread t) || t.data == null || !t.gateCtx().inUnit) return "command";
        CommandContextBuilder<CommandSourceStack> context = parse.getContext();
        String name = context.getNodes().isEmpty() ? "?" : context.getNodes().get(0).getNode().getName();
        String why = check(parse, context, name, t);
        if (why == null) {
            local.incrementAndGet();
            return null;
        }
        return "command " + name + ": " + why;
    }

    private static String check(ParseResults<CommandSourceStack> parse, CommandContextBuilder<CommandSourceStack> context, String name, RegionThread t) {
        if (!ON) return "switched off";
        if (t.inCell()) return "in a cell";
        if (parse.getReader().canRead() || !parse.getExceptions().isEmpty()) return "does not parse";
        if (context.getChild() != null || context.getCommand() == null) return "redirect";
        if (!name.equals("setblock") && !name.equals("summon")) return "other command";
        ParsedArgument<CommandSourceStack, ?> arg = context.getArguments().get("pos");
        CommandSourceStack source = context.getSource();
        if (arg == null || !(arg.getResult() instanceof Coordinates where)) return "no position";
        if (source.callback() != net.minecraft.commands.CommandResultCallback.EMPTY) return "result callback";
        if (!((rustcore.mixin.free.CommandSourceAccess) source).rustcore$silent()) return "not silent";
        FreeLevel fl = FreeLevel.of(source.getLevel());
        if (fl == null || fl != t.data.fl) return "other level";
        RegionData zone = fl.zoneAt(where.getBlockPos(source));
        return zone == t.data ? null : zone == null ? "no zone" : "other land";
    }
}
