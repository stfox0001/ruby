package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Free mode: which region ticks next on which pool thread. Earliest ideal start first; after a tick the next ideal start
 * is ideal + 50 ms, so a region that fell behind (held by the window, a slow tick) catches up with ticks back to back, as the original
 * server loop does. Only when it is more than 2 s behind (the original's "Can't keep up" limit, -Druby.free.catchUpMs; 0 drops
 * every missed tick, as before) are the missed ticks dropped. A region that took longer than 50 ms (without its gate waits,
 * {@link #BEHIND_EXCUSE}), or started more than 50 ms late, is behind: it parks first at the window, and regions that are behind use at most threads - 2 threads at once. No region owns a thread; an
 * idle region gives its thread back as soon as its tick is done.
 *
 * <p>The scheduler's lock is never held while the gate's lock is taken.
 */
final class Scheduler {
    static final long PERIOD = 50_000_000L;
    /**
     * One permit per region of the current level in lockstep. The legacy test flag
     * alone still grants one permit per window across all levels.
     */
    private final boolean levelBatches = Lockstep.on();
    final boolean lockstep = levelBatches || "on".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.lockstep"), "off").trim());
    private static final long MAX_WAIT = 5_000_000L;
    /**
     * -Druby.free.windowExcuse=off restores the old rule: a start that is late only because the region was held parked for the
     * window does not make the region "behind". Before, every region whose ideal start fell inside a long park (waiting for one slow
     * region) came back late, was marked behind and so was asked to park at once at the next window together with the slow one: all
     * regions then ticked once per window, at the slow region's rate. Now lateness counts from the end of the last window.
     */
    static final boolean WINDOW_EXCUSE = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.windowExcuse"), "on").trim());
    /**
     * -Druby.free.behindExcuse=off restores the old rule: time a tick spent waiting in the gate
     * (for an ENTER, a STOP, a lane, a chunk, a step of the Server thread, its own region held by another) is left out of {@code took}
     * when deciding whether the region is behind. Such a wait is somebody else's work, not this region's: before, a light region that
     * waited 10 ms for a neighbour's lane in a 45 ms tick came out at 55 ms, was marked behind, and so was asked to park first at the next
     * window and sat at its tick end until the slowest region ended, ticking at that region's rate. The real wall time still counts
     * everywhere else (the longest tick, the report, the catch-up of the ideal start). Never in lockstep, whose park order stays as it was.
     */
    static final boolean BEHIND_EXCUSE = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.behindExcuse"), "on").trim());
    /**
     * Shadow audit (RegionReport.park): the grace after which window STOP would stop a region mid-tick instead of waiting for its tick
     * end. A tick already running at the window's ask and still running at ask + grace is counted.
     */
    static final long SHADOW_GRACE = 5_000_000L;
    /** End of the last window (Server thread, after Gate.releaseWindow); no window ends while a region ticks. */
    private volatile long lastRelease;
    /** How far behind a region may fall before missed ticks are dropped instead of caught up. */
    static final long CATCH_UP = Math.max(0L, Long.getLong(rustcore.RubyProperties.key("ruby.free.catchUpMs"), 2000L)) * 1_000_000L;
    /**
     * -Druby.cells=on (rustcore.region.FreeCells): a pool thread with no region tick due helps an open wave of cells. A due region tick
     * always goes first, a helper stops after its current cell when a region tick is due, and helpers plus the threads of the waves leave
     * one pool thread free, so other regions keep their turn.
     */
    private static final boolean CELLS = rustcore.region.FreeCells.ON;
    /**
     * Leader scheduler (on by default; -Druby.free.schedLeader=off gives the old path, and with cells it is always off): one leader thread runs the
     * timed wait for the next due region; the other idle threads sleep on their own condition (LIFO), so a state change wakes one thread,
     * not all of them. When the leader claims a region it first hands the leadership to the top idle thread. The claim rule (earliest
     * ideal, the behind limit, lockstep) is the same; only which OS thread wakes and runs the tick changes.
     */
    static final boolean LEADER = !CELLS && !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.schedLeader"), "on").trim());
    /**
     * Home-thread affinity (on by default with leader; -Druby.free.schedHome=off disables it): a due region goes to the idle thread that ran its last tick
     * (cache-warm), handed over by the leader; otherwise it runs on the leader as before.
     */
    static final boolean HOME = LEADER && !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.schedHome"), "on").trim());
    /**
     * An idle follower's backstop wait. It is only a guard against a leader that died without leaving its seat (the follower then
     * takes the seat, counted as missedWake); normal hand-overs are signalled, so 1 s keeps the idle wakeups low.
     */
    private static final long BACKSTOP = 1_000_000_000L;

    final Global global;
    final Gate gate;
    final int size;
    final List<RegionThread> threads = new ArrayList<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** Under the lock: the thread that runs the timed wait (null when every thread is busy), and the idle followers, top first. */
    private RegionThread leader;
    private final java.util.ArrayDeque<RegionThread> idle = new java.util.ArrayDeque<>();
    /** When the leader's current wait ends at the latest (System.nanoTime), so a thread that comes back wakes it only when needed. */
    private long leaderWakeAt;
    // Scheduler counters, under the lock, summed until the next report.
    // wakeTimeout/wakeSignal: the leader's (or the old path's) timed waits; followerWoken/backstops: the followers' waits ("signal" and
    // "woken" include spurious wakeups, which a condition cannot tell apart).
    long wakeTimeout, wakeSignal, followerWoken, claims, handed, signals, signalAlls, backstops, missedWake, moves;
    /** The live regions of all levels, published by the window. */
    private List<RegionData> live = List.of();
    private boolean running = true;
    private int runningBehind;
    /** WATCHDOG: the pool threads for the monitor, which must not take the scheduler's lock. */
    private volatile RegionThread[] watched = new RegionThread[0];
    private final RegionWatchdog watchdog;
    // Counters, under the lock, summed until the next report.
    long ticks, refused, dropped, late;

    Scheduler(Global global, int size) {
        this.global = global;
        this.gate = global.gate;
        this.size = size;
        for (int i = 1; i <= size; i++) threads.add(new RegionThread(this, i));
        if (CELLS) {
            rustcore.region.FreeCells.helpers(size - 2);
            rustcore.region.FreeCells.wake = this::wake;
        }
        for (RegionThread t : threads) t.start();
        watched = threads.toArray(new RegionThread[0]);
        watchdog = RegionWatchdog.ON ? new RegionWatchdog(this) : null;
        if (watchdog != null) watchdog.start();
        // Ordered parallel (off by default): idle region threads run look-ahead batches; a published batch wakes one of them.
        if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Helpers.useRegionThreads(this::wakeIdle);
    }

    /** WATCHDOG: the monitor ends (after the pool, so that a stop that hangs in a region tick is still reported). */
    void finishWatchdog() {
        if (watchdog != null) watchdog.finish();
    }

    /** WATCHDOG: the pool threads now, without the lock. */
    RegionThread[] watched() {
        return watched;
    }

    /** Under the lock: nothing is due for this thread now; true if it should help a wave of cells instead (take then returns null). */
    private boolean help(RegionThread t) {
        if (!CELLS || !rustcore.region.FreeCells.wanted()) return false;
        t.helping = true;
        return true;
    }

    /** A helper between two cells: true when some region tick could start now (take would return it). */
    boolean regionDue() {
        lock.lock();
        try {
            if (!running || global.failed()) return true;
            long now = System.nanoTime();
            int limit = Math.max(1, size - 2);
            for (RegionData d : live) {
                if (d.claimed || d.region.retired() || d.region.parkWanted) continue;
                if (lockstep && d.lockTicks == 0) continue;
                if (d.behindNow && runningBehind >= limit) continue;
                // the same as take(): in lockstep a region with a tick left starts at once
                if (lockstep || d.ideal <= now) return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    /** Server thread, at the end of the window. A region seen for the first time may start at once. */
    void publish(List<RegionData> regions) {
        lock.lock();
        try {
            long now = System.nanoTime();
            for (RegionData d : regions) {
                if (d.known && !levelBatches) continue;
                d.known = true;
                d.ideal = now;
            }
            if (lockstep) for (RegionData d : regions) d.lockTicks = 1;
            live = List.copyOf(regions);
            // Global.tick calls wake() right after the window is released, and a thread woken here would only find the window still
            // holding every region; so the leader path does not signal here.
            if (!LEADER) signalAllOld();
        } finally {
            lock.unlock();
        }
    }

    /** A condition on the scheduler's lock, for a pool thread's own idle wait. */
    Condition newCondition() {
        return lock.newCondition();
    }

    /** Under the lock, old path: every waiting thread re-scans. */
    private void signalAllOld() {
        changed.signalAll();
        signalAlls++;
    }

    /** Under the lock: the leader re-scans (no one when every thread is busy: each scans when it comes back to take). */
    private void signalLeader() {
        RegionThread l = leader;
        if (l == null) return;
        l.idle.signal();
        signals++;
    }

    /** Under the lock: the top idle thread becomes the leader (none when no thread is idle). The old leader has left take or is leaving. */
    private void promote() {
        RegionThread n = idle.pollFirst();
        // A thread that died on the stack (a throw that skipped abandon) is passed over; a dead thread holds no handed region.
        while (n != null && !n.isAlive()) {
            n.idleWaiting = false;
            n = idle.pollFirst();
        }
        leader = n;
        if (n != null) {
            n.idleWaiting = false;
            n.idle.signal();
            signals++;
        }
    }

    /** Under the lock: this thread leaves take without a region. */
    private void leaveIdle(RegionThread t) {
        if (leader == t) promote();
        else if (t.idleWaiting) {
            idle.remove(t);
            t.idleWaiting = false;
        }
    }

    /** Lockstep: every live region has had its one tick since the last window. */
    boolean lockstepDone() {
        lock.lock();
        try {
            for (RegionData d : live) if (d.lockTicks != 0 && !d.region.retired()
                    && !(levelBatches && !d.claimed && d.region.frozen())) return false;
            return true;
        } finally {
            lock.unlock();
        }
    }

    void wake() {
        lock.lock();
        try {
            if (LEADER) signalLeader();
            else signalAllOld();
        } finally {
            lock.unlock();
        }
    }

    /** ISOLATE: a pool thread ends after its region froze (done() ran, take() will not): in the new path the leader re-scans. */
    void ended() {
        if (!LEADER) return; // the old done() already signalled every thread
        wake();
    }

    /** The next region for this thread, waiting until one is due; null when the scheduler stops, or when the thread should help cells (t.helping). */
    RegionData take(RegionThread t) {
        lock.lock();
        try {
            if (LEADER) {
                try {
                    return takeLed(t);
                } catch (Throwable x) {
                    // An Error (or a throw from retired/frozen/failed) ends this thread: it leaves the leader seat and the idle stack, and a
                    // region claimed for it is given back, so the other threads go on as the old path did after losing one pool thread.
                    abandon(t);
                    throw x;
                }
            }
            while (true) {
                if (!running || global.failed()) return null;
                // The window holds every region; land changes in it may already have cleared parkWanted of some.
                if (gate.holdsAll()) {
                    awaitNanos(MAX_WAIT);
                    continue;
                }
                long now = System.nanoTime();
                RegionData best = null;
                int limit = Math.max(1, size - 2);
                for (RegionData d : live) {
                    // parkWanted is read without the gate's lock; beginTick checks it again under the lock.
                    if (d.claimed || d.region.retired() || d.region.parkWanted) continue;
                    // ISOLATE: a frozen region never ticks again (beginTick would refuse it too).
                    if (Isolate.ON && d.region.frozen()) continue;
                    if (lockstep && d.lockTicks == 0) continue;
                    if (d.behindNow && runningBehind >= limit) continue;
                    if (best == null || d.ideal < best.ideal) best = d;
                }
                if (best == null) {
                    if (help(t)) return null;
                    if (rustcore.ordered.OrderedFlag.ON && help()) continue;
                    awaitNanos(MAX_WAIT);
                    continue;
                }
                long wait = lockstep ? 0 : best.ideal - now;
                if (wait > 0) {
                    if (help(t)) return null;
                    if (rustcore.ordered.OrderedFlag.ON && help()) continue;
                    awaitNanos(Math.min(wait, MAX_WAIT));
                    continue;
                }
                best.claimed = true;
                if (best.behindNow) runningBehind++;
                claims++;
                return best;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Under the lock: the region the old take() would pick now (the same filter and order), or null. */
    private RegionData best() {
        RegionData best = null;
        int limit = Math.max(1, size - 2);
        for (RegionData d : live) {
            // parkWanted is read without the gate's lock; beginTick checks it again under the lock.
            if (d.claimed || d.region.retired() || d.region.parkWanted) continue;
            // ISOLATE: a frozen region never ticks again (beginTick would refuse it too).
            if (Isolate.ON && d.region.frozen()) continue;
            if (lockstep && d.lockTicks == 0) continue;
            if (d.behindNow && runningBehind >= limit) continue;
            if (best == null || d.ideal < best.ideal) best = d;
        }
        return best;
    }

    /** Under the lock: claims the region as the old take() does. */
    private void claim(RegionData best) {
        best.claimed = true;
        if (best.behindNow) runningBehind++;
        claims++;
    }

    /**
     * Under the lock: take() with one leader. A thread that comes back scans once as every thread did before (and claims a due
     * region itself); then it leads if there is no leader, or else sleeps as a follower on its own condition. Only the leader runs the
     * timed wait (with the old 5 ms poll for the window and for parkWanted). When it claims a region it first promotes the top follower,
     * which re-scans at once, so regions that are due together still start one after the other. With home affinity, a due region whose last thread is an
     * idle follower is handed to it (claimed for it), and the leader scans on.
     */
    private RegionData takeLed(RegionThread t) {
        boolean entry = true;
        while (true) {
            // A handed region was claimed for this thread; it runs, as a region the old take() claimed always ran.
            RegionData h = t.handed;
            if (h != null) {
                t.handed = null;
                return h;
            }
            if (!running || global.failed()) {
                leaveIdle(t);
                return null;
            }
            if (leader == null) {
                if (!entry && t.idleWaiting) missedWake++; // a follower found the seat empty, or (backstop) its leader dead: should stay 0
                if (t.idleWaiting) {
                    idle.remove(t);
                    t.idleWaiting = false;
                }
                leader = t;
            }
            if (leader == t) {
                entry = false;
                // The window holds every region; land changes in it may already have cleared parkWanted of some.
                if (gate.holdsAll()) {
                    leaderWait(t, MAX_WAIT);
                    continue;
                }
                long now = System.nanoTime();
                RegionData best = best();
                if (best == null) {
                    if (rustcore.ordered.OrderedFlag.ON && help()) continue;
                    leaderWait(t, MAX_WAIT);
                    continue;
                }
                long wait = lockstep ? 0 : best.ideal - now;
                if (wait > 0) {
                    if (rustcore.ordered.OrderedFlag.ON && help()) continue;
                    leaderWait(t, Math.min(wait, MAX_WAIT));
                    continue;
                }
                RegionThread home = best.last;
                if (HOME && home != null && home != t && home.idleWaiting) {
                    claim(best);
                    handed++;
                    idle.remove(home);
                    home.idleWaiting = false;
                    home.handed = best;
                    home.idle.signal();
                    signals++;
                    continue;
                }
                claim(best);
                promote();
                return best;
            }
            // Not the leader.
            if (entry) {
                entry = false;
                if (!gate.holdsAll()) {
                    long now = System.nanoTime();
                    RegionData best = best();
                    if (best != null) {
                        long wait = lockstep ? 0 : best.ideal - now;
                        if (wait <= 0) {
                            claim(best);
                            // Another region may be due now too (done() lowered runningBehind, or a catching-up region): the old done()
                            // woke every idle thread for it, so the leader looks at once instead of after its poll. The leader is not
                            // null here (a thread that found none took the seat above).
                            try {
                                RegionData next = best();
                                if (next != null && (lockstep || next.ideal - now <= 0)) signalLeader();
                            } catch (Throwable x) {
                                unclaim(best); // this thread dies without running it
                                throw x;
                            }
                            return best;
                        }
                        // What this thread gave back (done) may be due before the leader looks again.
                        if (best.ideal - leaderWakeAt < 0) signalLeader();
                    }
                }
            }
            if (!t.idleWaiting) {
                idle.addFirst(t);
                t.idleWaiting = true;
            }
            long left;
            try {
                left = t.idle.awaitNanos(BACKSTOP);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                running = false;
                continue;
            }
            if (left <= 0) {
                backstops++;
                // The backstop's real job: a leader that died without leaving its seat (abandon() did not run) would otherwise leave
                // every follower asleep for good. This follower takes the seat and clears what dead threads left behind.
                RegionThread l = leader;
                if (l != null && l != t && !l.isAlive()) {
                    clearDead(); // counted as missedWake at the loop top
                    leader = null; // the loop top seats this thread
                }
            } else {
                followerWoken++;
            }
        }
    }

    /** Under the lock: a thread leaves take() by a throw; it holds no seat, no stack place and no handed region afterwards. */
    private void abandon(RegionThread t) {
        leaveIdle(t);
        RegionData h = t.handed;
        if (h != null) {
            t.handed = null;
            unclaim(h);
            signalLeader();
        }
    }

    /** Under the lock: a claim that never ran is undone (as done() does for the claim; no tick is counted). */
    private void unclaim(RegionData d) {
        d.claimed = false;
        if (d.behindNow) runningBehind--;
        claims--;
    }

    /**
     * Under the lock: dead pool threads (a throw that skipped abandon) leave the leader seat and the idle stack, and give back a
     * region handed to them. A thread made by replace() but not started yet is never on the stack and has no region, so it is left alone.
     */
    private void clearDead() {
        if (leader != null && !leader.isAlive()) leader = null;
        for (RegionThread d : threads) {
            if (d.isAlive()) continue;
            if (d.idleWaiting) {
                idle.remove(d);
                d.idleWaiting = false;
            }
            RegionData h = d.handed;
            if (h != null) {
                d.handed = null;
                unclaim(h);
            }
        }
    }

    /** Under the lock: the leader's timed wait on its own condition. */
    private void leaderWait(RegionThread t, long n) {
        leaderWakeAt = System.nanoTime() + n;
        try {
            long left = t.idle.awaitNanos(n);
            if (left <= 0) wakeTimeout++;
            else wakeSignal++;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }

    private void awaitNanos(long n) {
        if (rustcore.ordered.OrderedFlag.ON) orderedIdle++;
        try {
            long left = changed.awaitNanos(n);
            if (left <= 0) wakeTimeout++;
            else wakeSignal++;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        } finally {
            if (rustcore.ordered.OrderedFlag.ON) orderedIdle--;
        }
    }

    /** Threads waiting in take (under the lock; read without it by wakeIdle, a hint). */
    private volatile int orderedIdle;

    /**
     * Ordered parallel: with no region tick due (cells jobs, when there are any, come before this), one look-ahead batch runs on this
     * thread, without the scheduler's lock. A batch is short (tens of microseconds), so a region that becomes due waits at most that.
     */
    private boolean help() {
        if (!rustcore.ordered.Helpers.pending()) return false;
        lock.unlock();
        try {
            return rustcore.ordered.Helpers.runOne();
        } finally {
            lock.lock();
        }
    }

    /** Ordered parallel: a batch was published; one idle region thread looks at it. */
    private void wakeIdle() {
        if (!lock.tryLock()) return;
        try {
            changed.signal();
            signalLeader();
        } finally {
            lock.unlock();
        }
    }

    /** Server thread, right after the window released the regions. */
    void windowEnded(long now) {
        lastRelease = now;
    }

    /** After a tick (ran) or a refused start (the region was parked meanwhile). */
    void done(RegionThread t, RegionData d, long start, long end, boolean ran, long gateWait, long windowHeld) {
        boolean behind;
        lock.lock();
        try {
            d.claimed = false;
            if (d.behindNow) runningBehind--;
            if (ran) {
                if (lockstep) d.lockTicks = 0;
                ticks++;
                long took = end - start;
                long due = WINDOW_EXCUSE ? Math.max(d.ideal, lastRelease) : d.ideal;
                boolean wasLate = start - due > PERIOD;
                if (wasLate) {
                    late++;
                    d.late++;
                }
                long next = d.ideal + PERIOD;
                if (!levelBatches && end - next > CATCH_UP) {
                    long missed = (end - next) / PERIOD + 1;
                    dropped += missed;
                    d.dropped += (int) missed;
                    next = end;
                }
                d.ideal = next;
                // The region's own time is the tick without its gate waits; lockstep keeps the old rule bit for bit.
                long own = BEHIND_EXCUSE && !lockstep ? took - Math.max(0L, Math.min(gateWait, took)) : took;
                boolean tooLong = own > PERIOD;
                // Running mean of the tick time for StopRule: wall time without only the waits
                // the window STOP caused (Ctx.windowHeldNs). Every other wait (a lane, a chunk, another region) still delays the tick end the
                // window waits for, so leaving those out too (as BEHIND_EXCUSE does for "behind") let a 70 ms wall / 40 ms own region miss the STOP.
                // The STOP's own holds stay out, or one STOP would lengthen the tick and ask for the next. Not read in lockstep.
                d.ownMean = StopRule.mean(d.ownMean, took - Math.max(0L, Math.min(windowHeld, took)));
                behind = tooLong || wasLate;
                if (RegionReport.ON) {
                    if (tooLong) d.repBehindLong++;
                    if (wasLate) d.repBehindLate++;
                    if (!tooLong && took > PERIOD) d.repExcused++;
                }
                d.behindNow = behind;
                d.longest = Math.max(d.longest, took);
                d.threadsUsed |= 1L << (t.number & 63);
                if (d.last != t) {
                    if (d.last != null) moves++;
                    d.last = t;
                }
            } else {
                refused++;
                behind = d.behindNow;
            }
            // The thread goes back to take() next and scans there (waking the leader only if what it gave back is due before the
            // leader looks again); a thread that ends instead calls ended().
            if (!LEADER) signalAllOld();
        } finally {
            lock.unlock();
        }
        if (levelBatches) java.util.concurrent.locks.LockSupport.unpark(global.thread);
        if (ran) d.region.behind(gate, behind);
    }

    /**
     * Report, Server thread in the window: the region's scheduler counts since the last report (late, dropped, longest tick ms,
     * behind for a long tick, behind for a late start, excused by gate waits), reset.
     */
    long[] takeStats(RegionData d) {
        lock.lock();
        try {
            long[] out = {d.late, d.dropped, d.longest, d.repBehindLong, d.repBehindLate, d.repExcused};
            d.late = d.dropped = 0;
            d.longest = 0;
            d.repBehindLong = d.repBehindLate = d.repExcused = 0;
            return out;
        } finally {
            lock.unlock();
        }
    }

    /**
     * ISOLATE, Server thread in the window: a pool thread whose region was frozen has ended (or ends right after its tick); a fresh
     * thread with the same number takes its place, so nothing the old one had set for its thread (mods' thread locals, Forge's block
     * snapshots, the wire flag) carries over.
     */
    void replace(RegionThread old) {
        RegionThread fresh;
        lock.lock();
        try {
            int i = threads.indexOf(old);
            if (i < 0 || !running) return;
            fresh = new RegionThread(this, old.number);
            // The report sums these never-reset counters over the threads: the fresh one goes on from the old one's counts (the old
            // tick has ended; fresh is not started yet, so start() publishes them).
            fresh.holders.calls = old.holders.calls;
            fresh.holders.hits = old.holders.hits;
            fresh.leaf.outer = old.leaf.outer;
            fresh.leaf.nested = old.leaf.nested;
            // the wait counters too, else the next report takes the old thread's total off and shows a negative wait.
            System.arraycopy(old.ctx.waitNs, 0, fresh.ctx.waitNs, 0, old.ctx.waitNs.length);
            System.arraycopy(old.ctx.waitServerNs, 0, fresh.ctx.waitServerNs, 0, old.ctx.waitServerNs.length);
            System.arraycopy(old.ctx.ownWhyNs, 0, fresh.ctx.ownWhyNs, 0, old.ctx.ownWhyNs.length);
            threads.set(i, fresh);
            watched = threads.toArray(new RegionThread[0]);
            // No region is handed to the ended thread (it is never idle), and none keeps it as its home.
            for (RegionData d : live) if (d.last == old) d.last = null;
        } finally {
            lock.unlock();
        }
        fresh.start();
    }

    /** No new region ticks start; the threads end after their current tick. */
    void stopTaking() {
        if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Helpers.useRegionThreads(null);
        lock.lock();
        try {
            running = false;
            if (!LEADER) signalAllOld();
            // Every thread ends; a region already handed to a follower still runs on it, as a region claimed by the old take() did.
            // A busy thread sees running at its next take(); only the waiting ones are counted.
            else for (RegionThread t : threads) {
                t.idle.signal();
                if (t.idleWaiting || t == leader) signals++;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Waits up to the given time for all pool threads to end. */
    boolean join(long millis) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (RegionThread t : threads) {
            long left = end - System.nanoTime();
            if (left <= 0) return false;
            try {
                t.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (t.isAlive()) return false;
        }
        return true;
    }

    /** One line for the report; resets the counters. */
    String report() {
        lock.lock();
        try {
            long busy = 0;
            for (RegionThread t : threads) {
                busy += t.busyNanos;
                t.busyNanos = 0;
            }
            String s = String.format(java.util.Locale.ROOT, "pool %d threads, region ticks %d, refused %d, late %d, dropped %d, busy %.2f s; "
                    + "sched %s: wakeups %d timeout + %d woken, follower %d woken + %d backstop, claims %d (handed %d), signals %d + %d all, missedWake %d, "
                    + "thread changes %d",
                size, ticks, refused, late, dropped, busy / 1e9, HOME ? "leader+home" : LEADER ? "leader" : "old", wakeTimeout, wakeSignal,
                followerWoken, backstops, claims, handed, signals, signalAlls, missedWake, moves);
            ticks = refused = late = dropped = 0;
            wakeTimeout = wakeSignal = followerWoken = claims = handed = signals = signalAlls = backstops = missedWake = moves = 0;
            return s;
        } finally {
            lock.unlock();
        }
    }
}
