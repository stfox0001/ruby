package rustcore.free;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import rustcore.mixin.free.ChunkMapAccess;

/** Prevents player movement collision queries from triggering synchronous chunk loads. */
public final class MovePushback {
    private static final boolean ON = Global.THREADS && !"wait".equalsIgnoreCase(
        System.getProperty(rustcore.RubyProperties.key("ruby.free.moveIntoUnloaded"), "pushback").trim());
    private static final double COLLISION_EPS = 1.0E-7D;
    private static final double FLOAT_CHECK_MARGIN = 0.0625D;
    private static final long MAX_CHECKED_CHUNKS = 1024L;
    private static final int TICKET_REACH = 2;
    private static final TicketType TICKET = new TicketType(40L, TicketType.FLAG_LOADING | TicketType.FLAG_CAN_EXPIRE_IF_UNLOADED);
    private static final Set<UUID> PLAYERS = RegionReport.ON ? new HashSet<>() : null;
    private static long pushbacks, addedTickets, oversized;

    private MovePushback() {}

    public static boolean applies(ServerPlayer player) {
        if (!ON || Lockstep.on()) return false;
        Global g = Global.current();
        return g != null && Thread.currentThread() == g.thread && g.scheduler != null && !g.scheduler.lockstep && g.windowOpen && g.gate.holdsAll()
            && FreeLevel.of(player.level()) != null && !player.isSpectator()
            && !player.noPhysics && !player.isChangingDimension();
    }

    /** Returns true if the move sweep or destination floating check touches an unready chunk;
     * performs no level/block reads and nudges at most one nearby missing chunk with a short ticket. */
    public static boolean shouldReject(ServerPlayer player, double x, double y, double z,
                                       double lastGoodX, double lastGoodY, double lastGoodZ) {
        final double playerX = player.getX(), playerZ = player.getZ();
        final double tx = x - playerX, tz = z - playerZ;
        final double dx = x - lastGoodX, dz = z - lastGoodZ;
        if (tx == 0.0D && tz == 0.0D && y == player.getY() && dx == 0.0D && dz == 0.0D && y == lastGoodY) return false;
        AABB box = player.getBoundingBox();
        int x0 = minChunk(box.minX + Math.min(Math.min(0.0D, dx), tx - FLOAT_CHECK_MARGIN));
        int x1 = maxChunk(box.maxX + Math.max(Math.max(0.0D, dx), tx + FLOAT_CHECK_MARGIN));
        int z0 = minChunk(box.minZ + Math.min(Math.min(0.0D, dz), tz - FLOAT_CHECK_MARGIN));
        int z1 = maxChunk(box.maxZ + Math.max(Math.max(0.0D, dz), tz + FLOAT_CHECK_MARGIN));
        if ((x1 - (long) x0 + 1L) * (z1 - (long) z0 + 1L) > MAX_CHECKED_CHUNKS) {
            if (RegionReport.ON) oversized++;
            return true;
        }

        ServerChunkCache cache = player.level().getChunkSource();
        ChunkMapAccess chunks = (ChunkMapAccess) cache.chunkMap;
        for (int cz = z0; cz <= z1; cz++) {
            for (int cx = x0; cx <= x1; cx++) {
                ChunkHolder holder = chunks.rustcore$visible(ChunkPos.asLong(cx, cz));
                if (ready(holder)) continue;
                if (Math.abs(cx - (Mth.floor(playerX) >> 4)) <= TICKET_REACH
                    && Math.abs(cz - (Mth.floor(playerZ) >> 4)) <= TICKET_REACH
                    && (holder == null || holder.getTicketLevel() > ChunkLevel.byStatus(ChunkStatus.FULL))) {
                    ChunkPos pos = new ChunkPos(cx, cz);
                    cache.addTicketWithRadius(TICKET, pos, 0);
                    if (RegionReport.ON) addedTickets++;
                }
                return true;
            }
        }
        return false;
    }

    private static int minChunk(double min) {
        return (Mth.floor(min - COLLISION_EPS) - 1) >> 4;
    }

    private static int maxChunk(double max) {
        return (Mth.floor(max + COLLISION_EPS) + 1) >> 4;
    }

    private static boolean ready(ChunkHolder holder) {
        if (holder == null) return false;
        // The FULL status lookup reads the completed ChunkResult only (vanilla's getNow path).
        // Unlike asking for a future to be scheduled, it also works with C2ME's holder override.
        try {
            return holder.getChunkIfPresent(ChunkStatus.FULL) instanceof LevelChunk;
        } catch (CompletionException | CancellationException failedLoad) {
            return false;
        }
    }

    public static void recorded(ServerPlayer player) {
        if (!RegionReport.ON) return;
        pushbacks++;
        PLAYERS.add(player.getUUID());
    }

    static void report(Logger log) {
        if (!RegionReport.ON || !ON || Lockstep.on()) return;
        log.info("[ruby report] move pushback: movePushbacks={} players={} extraTickets={} oversized={}",
            pushbacks, PLAYERS.size(), addedTickets, oversized);
        pushbacks = addedTickets = oversized = 0;
        PLAYERS.clear();
    }
}
