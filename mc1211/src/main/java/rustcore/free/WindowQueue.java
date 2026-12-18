package rustcore.free;

import com.mojang.logging.LogUtils;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import org.slf4j.Logger;

/** Runs commands and foreign tasks while regions are stopped within the window budget,
 * preserving vanilla exception, re-entrancy, and 3-tick overdue rules. */
public final class WindowQueue {
    private static final Logger LOG = LogUtils.getLogger();
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    long ran, late;
    long slipped;

    public void add(Runnable task) {
        tasks.add(task);
    }

    public int size() {
        return tasks.size();
    }

    /** Runs at least one task on the server thread holding STOP, draining vanilla's queue first when serverFirst is true. */
    void run(MinecraftServer server, long budgetNanos, boolean serverFirst) {
        long end = System.nanoTime() + budgetNanos;
        Runnable t;
        boolean first = true;
        while (true) {
            if (serverFirst) {
                while (runServerNext(server)) slipped++;
            }
            if ((t = tasks.peek()) == null) break;
            if (!first && System.nanoTime() >= end && !overdue(server, t)) break;
            tasks.poll();
            first = false;
            runOne(server, t);
            ran++;
        }
        if (!tasks.isEmpty()) late++;
    }

    /** Inside managedBlock, polls vanilla's queue before this one to preserve cross-queue order. */
    boolean runNext(MinecraftServer server) {
        if (runServerNext(server)) {
            slipped++;
            return true;
        }
        Runnable t = tasks.poll();
        if (t == null) return false;
        runOne(server, t);
        ran++;
        return true;
    }

    static int drainServer(MinecraftServer server) {
        java.util.Queue<Runnable> q = ((rustcore.mixin.free.LoopQueueAccess) server).rustcore$pending();
        int n = 0;
        for (Runnable t; (t = q.poll()) != null; n++) runOne(server, t);
        return n;
    }

    static boolean runServerNext(MinecraftServer server) {
        Runnable t = ((rustcore.mixin.free.LoopQueueAccess) server).rustcore$pending().poll();
        if (t == null) return false;
        runOne(server, t);
        return true;
    }

    private static boolean overdue(MinecraftServer server, Runnable t) {
        return t instanceof TickTask tt && tt.getTick() + 3 < ((ServerTimes) server).rustcore$tickCountField();
    }

    private static void runOne(MinecraftServer server, Runnable t) {
        ChunkWait.Move previous = ChunkWait.enterWindowTask();
        try {
            if (t instanceof TickTask tt) {
                ((rustcore.mixin.free.ServerRunTaskAccess) server).rustcore$doRunTask(tt);
                return;
            }
            try {
                t.run();
            } catch (Exception e) {
                LOG.error(LogUtils.FATAL_MARKER, "Error executing task on {}", server.name(), e);
            }
        } finally {
            ChunkWait.leaveWindowTask(previous);
            Global g = Global.current();
            if (g != null) g.checkChunkWaitPark();
        }
    }
}
