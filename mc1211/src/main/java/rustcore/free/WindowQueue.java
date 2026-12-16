package rustcore.free;

import com.mojang.logging.LogUtils;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import org.slf4j.Logger;

/**
 * Tasks that must run with all regions stopped (plan section 2, step 2 of the Server thread's loop): commands and foreign tasks. Run at
 * the start of each window with a time budget; the rest waits for the next window, in order.
 *
 * <p>Part 1d: nothing feeds it yet, because no region runs on another thread; server.execute from a region tick on the Server thread
 * still goes to the server's own queue as in the original. Part 1e routes foreign tasks and commands here.
 *
 * <p>Each task runs as the original runs it (MinecraftServer.doRunTask): an exception is logged and the next task runs, and while a task
 * runs, runningTask() is true, so server.execute inside it is queued and not run at once. As in the original (MinecraftServer.shouldRun),
 * a task that waits for more than 3 ticks runs even when the budget is spent.
 */
public final class WindowQueue {
    private static final Logger LOG = LogUtils.getLogger();
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    long ran, late;
    /** Tasks of the server's own queue that ran inside the window, between window tasks (see {@link #run}). */
    long slipped;

    public void add(Runnable task) {
        tasks.add(task);
    }

    public int size() {
        return tasks.size();
    }

    /**
     * Server thread, holding the STOP. Always runs at least one task, so the queue moves even when the window is late.
     * <p>
     * serverFirst (part 1e while its loop runs): before each task the server's own queue is emptied first. A netty thread that read
     * looping as false just before the switch put its task T1 there and its next task T2 here; T1 can reach the server's queue after the
     * window opened, but once T2 is seen here T1 is visible there too (both queues publish safely, T1 was added first), so T1 runs before
     * T2. Without serverFirst (at stop, where looping is already false and new tasks of the server's queue come after the ones here; and
     * outside part 1e, where this queue stays empty) the server's queue is left to the original pollTask.
     */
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
            tasks.poll(); // only the Server thread takes from the queue, so this is t
            first = false;
            runOne(server, t);
            ran++;
        }
        if (!tasks.isEmpty()) late++;
    }

    /**
     * One task now, if there is one (MinecraftServer.pollTask inside the window, as managedBlock calls it): first one of the server's own
     * queue, for the same reason as in {@link #run}.
     */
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

    /**
     * Part 1e, when its loop begins (looping is set, so new tasks come here): the tasks still in the server's own queue run now, in order,
     * as the original runs them (doRunTask), all of them, before any region thread starts. Otherwise the original pollTask would run them
     * later on the Server thread while regions tick. Returns how many ran.
     */
    static int drainServer(MinecraftServer server) {
        java.util.Queue<Runnable> q = ((rustcore.mixin.free.LoopQueueAccess) server).rustcore$pending();
        int n = 0;
        for (Runnable t; (t = q.poll()) != null; n++) runOne(server, t);
        return n;
    }

    /** Inside the window: one task of the server's own queue, if one is there (one that came in late at the switch, Global.tellWindow). */
    static boolean runServerNext(MinecraftServer server) {
        Runnable t = ((rustcore.mixin.free.LoopQueueAccess) server).rustcore$pending().poll();
        if (t == null) return false;
        runOne(server, t);
        return true;
    }

    /** The original's rule for a task of the server: older than 3 ticks, it runs even without time left. */
    private static boolean overdue(MinecraftServer server, Runnable t) {
        return t instanceof TickTask tt && tt.getTick() + 3 < ((ServerTimes) server).rustcore$tickCountField();
    }

    private static void runOne(MinecraftServer server, Runnable t) {
        if (t instanceof TickTask tt) {
            ((rustcore.mixin.free.ServerRunTaskAccess) server).rustcore$doRunTask(tt);
            return;
        }
        try {
            t.run();
        } catch (Exception e) {
            LOG.error(LogUtils.FATAL_MARKER, "Error executing task on {}", server.name(), e);
        }
    }
}
