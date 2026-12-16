package rustcore.region;

import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.world.entity.Entity;

/**
 * Lets one region stop all others. The others stop between two entities, or where they want to stop the others themselves.
 * Progress is certain: when no region runs and nobody has the stop, one of the waiting regions gets it.
 */
final class Gate {
    /** READY is between two entities or before the first one. WAITS and STOPS are in the middle of an entity. */
    enum State { READY, RUN, WAITS, STOPS, DONE }

    /** The target of a stop which may touch any region. */
    static final int ANY = -1;
    /** Most stops are over before a thread could fall asleep and wake up again. About 20 to 50 microseconds. */
    private static final int SPINS = 1000;
    private static final long STALL = 10_000_000_000L;

    private final Object queue = new Object();
    private Region[] order = {};
    private int next;
    private boolean closed;
    volatile Consumer<Entity> tick;

    /** By number. All states change only while this object is locked. */
    private Region[] regions = {};
    private Region holder;
    private volatile int left;
    private volatile int wanted;
    /** Changes with every change somebody may wait for. */
    private volatile int turn;
    private volatile boolean broken;
    private Throwable error;
    private Region failed;
    /** The thread whose throw was recorded first. */
    private Thread failedOn;
    private Thread server;
    private boolean abandoned;
    private long wantedSince;
    /** Of the last phase: time in which somebody wanted or had a stop, and when the first worker ran out of work. */
    long stopNanos;
    volatile long firstIdle;
    int nested;

    /** Starts the regions in the given order. */
    void start(Region[] byNumber, Region[] order, Consumer<Entity> tick) {
        synchronized (this) {
            regions = byNumber;
            holder = null;
            wanted = 0;
            broken = false;
            error = null;
            failed = null;
            stopNanos = 0;
            nested = 0;
            server = Thread.currentThread();
            this.tick = tick;
            left = order.length;
        }
        synchronized (queue) {
            this.order = order;
            next = 0;
            firstIdle = 0;
            queue.notifyAll();
        }
    }

    Region take() {
        synchronized (queue) {
            while (next >= order.length) {
                if (closed) return null;
                if (left > 0 && firstIdle == 0) firstIdle = System.nanoTime();
                try {
                    queue.wait();
                } catch (InterruptedException e) {
                    // Nobody has a reason to interrupt these threads, and a phase must not lose one.
                }
            }
            return order[next++];
        }
    }

    void close() {
        synchronized (queue) {
            closed = true;
            queue.notifyAll();
        }
    }

    /** Before every entity. False when another region has failed and this one should end here. */
    boolean between(Region r) {
        if (wanted == 0 && r.state == State.RUN) return !broken;
        synchronized (this) {
            r.state = State.READY;
            changed();
        }
        await(r, false);
        return !broken;
    }

    /** Returns when all others stand still. The target is the region which will be touched. */
    void stopOthers(Region r, int target) {
        synchronized (this) {
            r.state = State.WAITS;
            r.target = target;
            if (wanted == 0) wantedSince = System.nanoTime();
            wanted = wanted + 1;
            changed();
        }
        await(r, true);
    }

    void letOthersRun(Region r) {
        synchronized (this) {
            holder = null;
            r.state = State.RUN;
            wanted = wanted - 1;
            if (wanted == 0) stopNanos += System.nanoTime() - wantedSince;
            changed();
        }
    }

    void done(Region r) {
        boolean last;
        synchronized (this) {
            r.state = State.DONE;
            last = left == 1;
            changed();
            left = left - 1;
        }
        if (last) LockSupport.unpark(server);
    }

    void fail(Region r, Throwable e) {
        synchronized (this) {
            if (failed == null) {
                failed = r;
                error = e;
                failedOn = Thread.currentThread();
            } else if (e != error) {
                error.addSuppressed(e);
            }
            broken = true;
            changed();
        }
    }

    private boolean halfDone(Region r, Region asking, int target) {
        return r != asking && (target == ANY || r.id == target) && r.state == State.WAITS;
    }

    private boolean halfDone(Region asking, int target) {
        for (Region r : regions) if (halfDone(r, asking, target)) return true;
        return false;
    }

    /**
     * The one who has the stop touches this region. If that one is in the middle of an entity, nobody can go back: this is the one gap
     * in the isolation. It is counted once for each pair, and both entities stay with the server thread for a while.
     */
    synchronized void touch(Region asking, int target) {
        for (Region r : regions) {
            if (!halfDone(r, asking, target) || r.touchedBy == asking.current) continue;
            r.touchedBy = asking.current;
            nested++;
            r.keepSerial();
            asking.keepSerial();
        }
    }

    /** See {@link Phase#lend}. Locked, so that a worker which was given up cannot take the place of the server thread again. */
    synchronized void lend(Thread thread) {
        if (!abandoned) Phase.lend(thread);
    }

    /** After finish gave up. The server thread goes on, so it must be itself again, whatever the worker is doing. */
    void abandon() {
        synchronized (this) {
            abandoned = true;
            Phase.lend(server);
        }
        close();
    }

    private void changed() {
        if (holder == null && wanted > 0) choose();
        turn = turn + 1;
        notifyAll();
    }

    /** Own matters first. Who wants to touch another region waits until that one is between two entities, if that can happen. */
    private void choose() {
        Region own = null, free = null, any = null;
        for (Region r : regions) {
            if (r.state == State.RUN) return;
            if (r.state != State.WAITS) continue;
            if (any == null) any = r;
            if (own == null && r.target == r.id) own = r;
            if (free == null && !halfDone(r, r.target)) free = r;
        }
        // When half finished entities need each other, the lower number goes first.
        holder = own != null ? own : free != null ? free : any;
        if (holder != null) touch(holder, holder.target);
    }

    private void await(Region r, boolean stop) {
        long begin = System.nanoTime();
        boolean slept = false, sleep = false;
        while (true) {
            int seen;
            synchronized (this) {
                if (stop ? holder == r : wanted == 0 || broken) {
                    r.state = stop ? State.STOPS : State.RUN;
                    break;
                }
                if (sleep) {
                    try {
                        wait(1000);
                    } catch (InterruptedException e) {
                        // See take.
                    }
                    slept = true;
                    continue;
                }
                seen = turn;
            }
            for (int i = 0; i < SPINS && turn == seen; i++) Thread.onSpinWait();
            sleep = turn == seen;
        }
        long time = System.nanoTime() - begin;
        r.waited += time;
        if (slept) r.slept++;
    }

    /** The server thread waits here and does nothing else: no tasks, no packets, no chunks. False when the time is over. */
    boolean finish(long giveUp) {
        long begin = System.nanoTime(), since = begin, last = -1;
        boolean told = false;
        while (left > 0) {
            LockSupport.parkNanos(this, 1_000_000_000L);
            long now = System.nanoTime(), progress = turn;
            for (Region r : regions) progress += r.ticked;
            if (progress != last) {
                last = progress;
                since = now;
                told = false;
            } else if (!told && now - since > STALL) {
                told = true;
                stalled();
            }
            if (giveUp > 0 && now - begin > giveUp) return left == 0;
        }
        return true;
    }

    /** Of the phase that just ended. */
    synchronized Throwable error() {
        return error;
    }

    /** Of the phase that just ended: the thread that threw first, null without a throw. */
    synchronized Thread failedOn() {
        return failedOn;
    }

    private void stalled() {
        StringBuilder out = new StringBuilder("[ruby] region workers made no progress for 10 s");
        synchronized (this) {
            out.append(holder == null ? ", nobody has the stop" : ", region " + holder.id + " has the stop").append(", wanted ").append(wanted);
            for (Region r : regions) {
                Entity e = r.current;
                out.append("\n  region ").append(r.id).append(' ').append(r.state).append(" target ").append(r.target).append(" after ").append(r.ticked).append(" of ").append(r.work.size())
                    .append(" entities, now ").append(e == null ? "none" : e.getClass().getName() + " id " + e.getId());
            }
        }
        Thread.getAllStackTraces().forEach((thread, stack) -> {
            out.append("\n").append(thread.getName()).append(' ').append(thread.getState());
            for (StackTraceElement at : stack) out.append("\n    at ").append(at);
        });
        Phase.LOG.error(out.toString());
    }
}
