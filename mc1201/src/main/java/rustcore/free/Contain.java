package rustcore.free;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Check 4 containment routes unsafe entity adds and tracker removals to the server thread.
 * In lockstep they run once all workers of this level have joined, before the next level.
 * Otherwise they run in the next window. Strict mode refuses the first failure or stops
 * the server on a failed second probe.
 */
public final class Contain {
    private static final Logger LOG = LoggerFactory.getLogger("ruby");
    /** -Druby.scan.check4: contain (default) or strict. */
    public static final boolean STRICT = "strict".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.scan.check4"), "contain").trim());

    private static volatile String why;
    private static volatile long handed;

    private Contain() {}

    /** Entity adds of region threads go to the Server thread from now on; logs once why. */
    public static synchronized void engage(String run, String failure, String mod) {
        if (why != null) return;
        why = run + ": " + failure;
        if (Lockstep.on()) {
            LOG.warn("[ruby] Startup probe 4 ({}) failed; region entity adds and untracks will be handled on the server thread before this level ends. Mod: {}, reason: {}", run, mod, failure);
            return;
        }
        LOG.warn("[ruby] Startup probe 4 ({}) failed; non-lockstep server keeps regions enabled without falling back or stopping. Region entity adds are now queued for the server thread "
                + "in the next window. Suspected mod: {}. Reason: {} (-Druby.scan.check4=strict restores the strict rule: disable regions or stop)", run, mod, failure);
    }

    public static boolean on() {
        return why != null;
    }

    public static String why() {
        return why;
    }

    public static long handed() {
        return handed;
    }

    /** ServerChunkCache.removeEntity at its head (ContainTrackMixin): true when the untracking was handed to the Server thread. */
    public static boolean handOffUntrack(net.minecraft.server.level.ServerChunkCache cache, Entity entity) {
        if (why == null) return false;
        Thread c = Thread.currentThread();
        if (!(c instanceof RegionThread) && !Probe.isProbe(c)) return false;
        MinecraftServer server = cache.getLevel().getServer();
        handedUntrack++;
        dispatch(server, () -> cache.removeEntity(entity));
        return true;
    }

    private static volatile long handedUntrack;

    public static long handedUntrack() {
        return handedUntrack;
    }

    /**
     * ServerLevel.addEntity at its head: true when the add was handed to the Server thread (the caller answers true, as the add will
     * happen; vanilla answers the same for an add it accepts). Players are never handed (the Server thread adds them itself).
     */
    public static boolean handOff(ServerLevel level, Entity entity) {
        if (why == null || entity instanceof Player) return false;
        Thread c = Thread.currentThread();
        if (!(c instanceof RegionThread) && !Probe.isProbe(c)) return false;
        MinecraftServer server = level.getServer();
        handed++;
        // tell, not execute: execute on a region thread runs the task inline (Global.runHere); tell queues it for the window
        // (ServerTaskMixin: the window queue once region threads loop, before that the server's own queue, which the start drains first).
        dispatch(server, () -> {
            if (!entity.isRemoved() && level.getEntity(entity.getUUID()) == null) level.addFreshEntity(entity);
        });
        return true;
    }

    private static void dispatch(MinecraftServer server, Runnable action) {
        if (Lockstep.on() && Thread.currentThread() instanceof RegionThread worker)
            worker.scheduler.global.round.handOff(action);
        else server.tell(new TickTask(server.getTickCount(), action));
    }
}
