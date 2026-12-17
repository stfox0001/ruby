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

/**
 * Commands that mod code runs inside a region tick and that only change land of that region: /setblock and /summon at a position the
 * region owns. They do what the region's own block and entity code does all the time, so no other region has to stand still for them.
 * DeceasedCraft places its cars, guns and NPCs in newly explored land this way (KubeJS runCommandSilent), about 100 commands in 10 s;
 * each one stopped every region until the explorer's unit ended, and the players at home felt it.
 * Anything else (other commands, a redirect such as /execute, another level, land of another region, a source that talks to
 * players or keeps a result, a cell) still takes the STOP. -Druby.free.localCommands=false: the STOP for every command, as before.
 */
public final class LocalCommands {
    public static final boolean ON = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.localCommands")));
    public static final AtomicLong local = new AtomicLong();

    /** -Druby.free.commandBlocksInWindow=false: a command block runs inside its region's tick and takes the STOP, as before. */
    public static final boolean IN_WINDOW = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.commandBlocksInWindow")));
    public static final AtomicLong windowed = new AtomicLong(), kept = new AtomicLong();

    private LocalCommands() {}

    /**
     * A command block may run any command, so nothing else may run beside it. Its tick from a region therefore moves to the next window
     * of the global tick (usually the same tick, at most the queue's budget later), where all regions are parked already, instead of
     * stopping them once more and until the region's unit ends. Buildings of DeceasedCraft hold command blocks that place vehicles, so
     * an exploring player ran about ten of them a second. Lockstep servers keep the original place in the tick.
     * Only impulse blocks without a condition: a repeating or conditional one depends on its exact place in the tick. If the block or its
     * command is replaced before the window, nothing runs. True: queued, the caller does nothing more.
     */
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

    /** Null when the command can run beside the other regions, else why not (for the report). Called at the head of Commands.performCommand. */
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
