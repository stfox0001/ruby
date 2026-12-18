package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Schedules the earliest ideal region tick with vanilla-style catch-up and behind-region concurrency limits.
 * Threading: never acquire the gate lock while holding the scheduler lock. */
final class Scheduler {
    static final long PERIOD = 50_000_000L;
    private final boolean levelBatches = Lockstep.on();
    final boolean lockstep = levelBatches || "on".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.lockstep"), "off").trim());
    private static final long MAX_WAIT = 5_000_000L;
    /** Counts lateness from the end of the last window rather than while parked. */
    static final boolean WINDOW_EXCUSE = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.windowExcuse"), "on").trim());
    /** Excludes gate wait time from own-tick duration when deciding behindness (disabled in lockstep). */
    static final boolean BEHIND_EXCUSE = !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.behindExcuse"), "on").trim());
    static final long SHADOW_GRACE = 5_000_000L;
    /** End of the last window (Server thread, after Gate.releaseWindow). */
    private volatile long lastRelease;
    static final long CATCH_UP = Math.max(0L, Long.getLong(rustcore.RubyProperties.key("ruby.free.catchUpMs"), 2000L)) * 1_000_000L;
    private static final boolean CELLS = rustcore.region.FreeCells.ON;
    /** Leader/follower scheduling: one leader runs timed waits; idle followers sleep on their own condition. */
    static final boolean LEADER = !CELLS && !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.schedLeader"), "on").trim());
    static final boolean HOME = LEADER && !"off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.free.schedHome"), "on").trim());
    /** Guard timeout for idle followers in case the leader thread dies without handing off. */
    private static final long BACKSTOP = 1_000_000_000L;

    final Global global;
    final Gate gate;
    final int size;
    final List<RegionThread> threads = new ArrayList<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** Under lock: current timed-wait leader (null if all busy) and LIFO idle followers. */
    private RegionThread leader;
    private final java.util.ArrayDeque<RegionThread> idle = new java.util.ArrayDeque<>();
    private long leaderWakeAt;
    long wakeTimeout, wakeSignal, followerWoken, claims, handed, signals, signalAlls, backstops, missedWake, moves;
    private List<RegionData> live = List.of();
    private boolean running = true;
    private int runningBehind;
    /** Volatile snapshot of pool threads for the watchdog, which must not take the scheduler lock. */
    private volatile RegionThread[] watched = new RegionThread[0];
    private final RegionWatchdog watchdog;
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
        if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Helpers.useRegionThreads(this::wakeIdle);
    }

    void finishWatchdog() {
        if (watchdog != null) watchdog.finish();
    }

    RegionThread[] watched() {
        return watched;
    }

    private boolean help(RegionThread t) {
        if (!CELLS || !rustcore.region.FreeCells.wanted()) return false;
        t.helping = true;
        return true;
    }

    /** Returns true when a region tick could start now. */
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
                if (lockstep || d.ideal <= now) return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    /** Server thread, at window end: publishes live regions; new regions may start immediately. */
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
            // Leader path relies on Global.tick's wake() after window release.
            if (!LEADER) signalAllOld();
        } finally {
            lock.unlock();
        }
    }

    Condition newCondition() {
        return lock.newCondition();
    }

    private void signalAllOld() {
        changed.signalAll();
        signalAlls++;
    }

    private void signalLeader() {
        RegionThread l = leader;
        if (l == null) return;
        l.idle.signal();
        signals++;
    }

    /** Under lock: promotes the top live idle follower to leader. */
    private void promote() {
        RegionThread n = idle.pollFirst();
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

    private void leaveIdle(RegionThread t) {
        if (leader == t) promote();
        else if (t.idleWaiting) {
            idle.remove(t);
            t.idleWaiting = false;
        }
    }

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

    /** Wakes the leader after a pool thread exits on a frozen region. */
    void ended() {
        if (!LEADER) return;
        wake();
    }

    /** Blocks until a region is due and claims it, or returns null on stop or cell-helping. */
    RegionData take(RegionThread t) {
        lock.lock();
        try {
            if (LEADER) {
                try {
                    return takeLed(t);
                } catch (Throwable x) {
                    // Release leader/idle state and return any handed region if this thread dies.
                    abandon(t);
                    throw x;
                }
            }
            while (true) {
                if (!running || global.failed()) return null;
                if (gate.holdsAll()) {
                    awaitNanos(MAX_WAIT);
                    continue;
                }
                long now = System.nanoTime();
                RegionData best = null;
                int limit = Math.max(1, size - 2);
                for (RegionData d : live) {
                    // parkWanted is read lock-free here; beginTick re-checks it under the gate lock.
                    if (d.claimed || d.region.retired() || d.region.parkWanted) continue;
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

    private RegionData best() {
        RegionData best = null;
        int limit = Math.max(1, size - 2);
        for (RegionData d : live) {
            if (d.claimed || d.region.retired() || d.region.parkWanted) continue;
            if (Isolate.ON && d.region.frozen()) continue;
            if (lockstep && d.lockTicks == 0) continue;
            if (d.behindNow && runningBehind >= limit) continue;
            if (best == null || d.ideal < best.ideal) best = d;
        }
        return best;
    }

    private void claim(RegionData best) {
        best.claimed = true;
        if (best.behindNow) runningBehind++;
        claims++;
    }

    /** Under lock: leader/follower claim loop with optional home-thread handoff. */
    private RegionData takeLed(RegionThread t) {
        boolean entry = true;
        while (true) {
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
                if (!entry && t.idleWaiting) missedWake++;
                if (t.idleWaiting) {
                    idle.remove(t);
                    t.idleWaiting = false;
                }
                leader = t;
            }
            if (leader == t) {
                entry = false;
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
            if (entry) {
                entry = false;
                if (!gate.holdsAll()) {
                    long now = System.nanoTime();
                    RegionData best = best();
                    if (best != null) {
                        long wait = lockstep ? 0 : best.ideal - now;
                        if (wait <= 0) {
                            claim(best);
                            // Wake the leader if another region is also due now.
                            try {
                                RegionData next = best();
                                if (next != null && (lockstep || next.ideal - now <= 0)) signalLeader();
                            } catch (Throwable x) {
                                unclaim(best);
                                throw x;
                            }
                            return best;
                        }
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
                RegionThread l = leader;
                if (l != null && l != t && !l.isAlive()) {
                    clearDead();
                    leader = null;
                }
            } else {
                followerWoken++;
            }
        }
    }

    private void abandon(RegionThread t) {
        leaveIdle(t);
        RegionData h = t.handed;
        if (h != null) {
            t.handed = null;
            unclaim(h);
            signalLeader();
        }
    }

    private void unclaim(RegionData d) {
        d.claimed = false;
        if (d.behindNow) runningBehind--;
        claims--;
    }

    /** Under lock: cleans up leader/idle state and handed regions left by dead pool threads. */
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

    /** Hint count of threads waiting in take (updated under lock, read lock-free). */
    private volatile int orderedIdle;

    /** Runs one pending look-ahead batch without holding the scheduler lock. */
    private boolean help() {
        if (!rustcore.ordered.Helpers.pending()) return false;
        lock.unlock();
        try {
            return rustcore.ordered.Helpers.runOne();
        } finally {
            lock.lock();
        }
    }

    private void wakeIdle() {
        if (!lock.tryLock()) return;
        try {
            changed.signal();
            signalLeader();
        } finally {
            lock.unlock();
        }
    }

    void windowEnded(long now) {
        lastRelease = now;
    }

    /** Releases a claimed region after a tick or refused start and updates behindness and catch-up. */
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
                long own = BEHIND_EXCUSE && !lockstep ? took - Math.max(0L, Math.min(gateWait, took)) : took;
                boolean tooLong = own > PERIOD;
                // StopRule mean excludes only window STOP holds (other waits still delay tick end);
                // excluding STOP holds avoids a STOP lengthening the tick and triggering the next.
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
            if (!LEADER) signalAllOld();
        } finally {
            lock.unlock();
        }
        if (levelBatches) java.util.concurrent.locks.LockSupport.unpark(global.thread);
        if (ran) d.region.behind(gate, behind);
    }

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

    /** Server thread in window: replaces an exited pool thread so thread-local state does not leak. */
    void replace(RegionThread old) {
        RegionThread fresh;
        lock.lock();
        try {
            int i = threads.indexOf(old);
            if (i < 0 || !running) return;
            fresh = new RegionThread(this, old.number);
            // Carry over monotonic report counters so diffs never go negative.
            fresh.holders.calls = old.holders.calls;
            fresh.holders.hits = old.holders.hits;
            fresh.leaf.outer = old.leaf.outer;
            fresh.leaf.nested = old.leaf.nested;
            System.arraycopy(old.ctx.waitNs, 0, fresh.ctx.waitNs, 0, old.ctx.waitNs.length);
            System.arraycopy(old.ctx.waitServerNs, 0, fresh.ctx.waitServerNs, 0, old.ctx.waitServerNs.length);
            System.arraycopy(old.ctx.ownWhyNs, 0, fresh.ctx.ownWhyNs, 0, old.ctx.ownWhyNs.length);
            threads.set(i, fresh);
            watched = threads.toArray(new RegionThread[0]);
            for (RegionData d : live) if (d.last == old) d.last = null;
        } finally {
            lock.unlock();
        }
        fresh.start();
    }

    /** Stops starting new region ticks; pool threads exit after their current tick. */
    void stopTaking() {
        if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Helpers.useRegionThreads(null);
        lock.lock();
        try {
            running = false;
            if (!LEADER) signalAllOld();
            else for (RegionThread t : threads) {
                t.idle.signal();
                if (t.idleWaiting || t == leader) signals++;
            }
        } finally {
            lock.unlock();
        }
    }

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
