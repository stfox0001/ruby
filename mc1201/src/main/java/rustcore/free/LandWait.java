package rustcore.free;

import java.util.Comparator;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;

/**
 * A player teleported into land that is not loaded: the original waits for the chunk inside the teleport, and with it every region stood
 * still, for seconds in new land. The Server thread only waits there, so the regions tick on until the land is ready (Global.pause); then
 * they are all held again and the teleport goes on as the original does it. Only from a player's packet or a command, where no list of a
 * level is being walked. -Druby.free.teleportPause=false turns it off.
 */
public final class LandWait {
    private static final boolean ON = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.teleportPause")));
    /** The original does not wait at all: a teleport waits for its land at most this long, then goes on as the original does. */
    private static final long LIMIT = 1_000_000_000L;
    /** Holds the land for the teleport that follows at once; a few seconds, as it may be refused. */
    private static final TicketType<ChunkPos> TICKET = TicketType.create("ruby_teleport", Comparator.comparingLong(ChunkPos::toLong), 60);

    private static boolean queue, waiting;
    private static int commands;
    static long count, waits, longest;

    static void queue(boolean running) {
        queue = running;
        if (running) commands = 0;
    }

    /** Server thread, around a command. */
    public static void command(boolean begins) {
        Global g = Global.current();
        if (g != null && Thread.currentThread() == g.thread) commands = Math.max(0, commands + (begins ? 1 : -1));
    }

    public static void before(ServerLevel level, double x, double z) {
        Global g = Global.current();
        if (!ON || g == null || Thread.currentThread() != g.thread || waiting || !queue && commands == 0) return;
        if (!g.globalOpen || !g.landOpen || g.stopWindow() || !g.gate.holdsAll() || Lockstep.on()) return;
        if (!Double.isFinite(x) || !Double.isFinite(z) || Math.abs(x) > 3.0e7 || Math.abs(z) > 3.0e7 || FreeLevel.of(level) == null) return;
        int x0 = Mth.floor(x - 1.5) >> 4, x1 = Mth.floor(x + 1.5) >> 4, z0 = Mth.floor(z - 1.5) >> 4, z1 = Mth.floor(z + 1.5) >> 4;
        if (ready(level, x0, x1, z0, z1)) return;
        level.getChunkSource().addRegionTicket(TICKET, new ChunkPos(Mth.floor(x) >> 4, Mth.floor(z) >> 4), 1, new ChunkPos(Mth.floor(x) >> 4, Mth.floor(z) >> 4));
        long t = System.nanoTime();
        waiting = true;
        // Inside the tick the original holds back every packet sent on the Server thread until the tick ends, and region threads count as
        // that thread: the players of the regions that tick on would see nothing until the wait is over.
        java.util.List<ServerPlayer> held = new java.util.ArrayList<>();
        for (ServerPlayer p : level.getServer().getPlayerList().getPlayers()) {
            if (p.connection == null || !((rustcore.mixin.free.FlushAccess) p.connection).rustcore$flushHeld()) continue;
            held.add(p);
            p.connection.resumeFlushing();
        }
        try {
            g.pause(() -> ready(level, x0, x1, z0, z1), LIMIT);
        } finally {
            for (ServerPlayer p : held) p.connection.suspendFlushing();
            waiting = false;
        }
        waits++;
        longest = Math.max(longest, System.nanoTime() - t);
    }

    private static boolean ready(ServerLevel level, int x0, int x1, int z0, int z1) {
        for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) if (level.getChunkSource().getChunkNow(x, z) == null) return false;
        return true;
    }

    private LandWait() {}
}
