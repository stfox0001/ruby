package rustcore.region;

import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.world.entity.Entity;

/** Coordinates stop-the-world pauses between parallel regions so one region can safely touch another.
 * All region state transitions happen under the Gate monitor; progress is guaranteed when no region runs. */
final class Gate {
    enum State { READY, RUN, WAITS, STOPS, DONE }

    static final int ANY = -1;
    private static final int SPINS = 1000;
    private static final long STALL = 10_000_000_000L;

    private final Object queue = new Object();
    private Region[] order = {};
    private int next;
    private boolean closed;
    volatile Consumer<Entity> tick;

    private Region[] regions = {};
    private Region holder;
    private volatile int left;
    private volatile int wanted;
    private volatile int turn;
    private volatile boolean broken;
    private Throwable error;
    private Region failed;
    private Thread failedOn;
    private Thread server;
    private boolean abandoned;
    private long wantedSince;
    long stopNanos;
    volatile long firstIdle;
    int nested;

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

    /** Called before each entity; parks if a stop is requested and returns false if another region failed. */
    boolean between(Region r) {
        if (wanted == 0 && r.state == State.RUN) return !broken;
        synchronized (this) {
            r.state = State.READY;
            changed();
        }
        await(r, false);
        return !broken;
    }

    /** Waits until all other regions are stopped and grants this region exclusive access to target. */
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

    /** Marks both regions' entities serial if a stop touches a region paused mid-entity. */
    synchronized void touch(Region asking, int target) {
        for (Region r : regions) {
            if (!halfDone(r, asking, target) || r.touchedBy == asking.current) continue;
            r.touchedBy = asking.current;
            nested++;
            r.keepSerial();
            asking.keepSerial();
        }
    }

    /** Synchronized with abandon() so a timed-out worker cannot reclaim the server thread identity. */
    synchronized void lend(Thread thread) {
        if (!abandoned) Phase.lend(thread);
    }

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

    /** Grants the stop to own-region waits first, then non-mid-entity targets, then lowest region ID. */
    private void choose() {
        Region own = null, free = null, any = null;
        for (Region r : regions) {
            if (r.state == State.RUN) return;
            if (r.state != State.WAITS) continue;
            if (any == null) any = r;
            if (own == null && r.target == r.id) own = r;
            if (free == null && !halfDone(r, r.target)) free = r;
        }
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

    /** Server thread waits until all regions finish or giveUp elapses, logging stalls after STALL. */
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

    synchronized Throwable error() {
        return error;
    }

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
