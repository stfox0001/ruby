package rustcore.free;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Owns a region's sections, clock, and per-section task inbox across thread changes.
 * Locking: parts are governed by Gate; inbox uses its own monitor; Gate fields below are updated under Gate's lock. */
public final class Region extends Gate.Res {
    public record Task(long number, long section, Object payload) {}

    public final int id;
    public final boolean isVoid;
    final Clock.Own clock;
    final Map<Long, Part> parts = new HashMap<>();
    private final Map<Long, ArrayDeque<Task>> inbox = new java.util.LinkedHashMap<>();
    private int waiting;
    public Object game;
    volatile boolean retired;
    /** Frozen after a tick threw (isolate mode): never ticks or merges again until its chunks unload. */
    private volatile boolean frozen;

    int serverWants, enterWants;
    boolean behind, ticking;
    boolean failing;
    /** Volatile for lock-free scheduler checks; Gate.beginTick re-checks under the gate lock. */
    volatile boolean parkWanted;
    /** Gate.WANT_* bitmask written under gate lock and read lock-free at item safe points; Gate.yieldUnit re-checks under lock. */
    volatile int wanted;

    Region(int id, boolean isVoid, Clock.Own clock) {
        super((isVoid ? "VOID" : "region ") + id);
        this.id = id;
        this.isVoid = isVoid;
        this.clock = clock;
    }

    public Clock.Own clock() {
        return clock;
    }

    public Set<Long> sections() {
        return Collections.unmodifiableSet(parts.keySet());
    }

    public Part part(long section) {
        return parts.get(section);
    }

    public boolean retired() {
        return retired;
    }

    public boolean frozen() {
        return frozen;
    }

    public void freeze() {
        frozen = true;
    }

    public void behind(Gate gate, boolean value) {
        synchronized (gate) {
            if (behind == value) return;
            behind = value;
            gate.changed();
        }
    }

    /** Enqueues a task if this region still owns its section; false tells the sender to re-resolve the owner. */
    boolean offer(Task t, Land land) {
        synchronized (inbox) {
            if (retired || land.owner(t.section()) != this) return false;
            inbox.computeIfAbsent(t.section(), k -> new ArrayDeque<>()).add(t);
            waiting++;
            return true;
        }
    }

    public List<Task> takeTasks() {
        synchronized (inbox) {
            List<Task> out = new ArrayList<>(waiting);
            for (ArrayDeque<Task> q : inbox.values()) out.addAll(q);
            inbox.clear();
            waiting = 0;
            return out;
        }
    }

    public int waitingTasks() {
        synchronized (inbox) {
            return waiting;
        }
    }

    /** Server thread (holding both regions): prepends moved tasks ahead of any newer tasks in the target region. */
    void moveTasks(Region to, Set<Long> sections) {
        synchronized (inbox) {
            synchronized (to.inbox) {
                for (Long s : sections == null ? new ArrayList<>(inbox.keySet()) : sections) {
                    ArrayDeque<Task> moved = inbox.remove(s);
                    if (moved == null) continue;
                    waiting -= moved.size();
                    to.waiting += moved.size();
                    ArrayDeque<Task> there = to.inbox.get(s);
                    if (there != null) moved.addAll(there);
                    to.inbox.put(s, moved);
                }
            }
        }
    }

    /** Server thread: marks retired and moves all remaining inbox tasks into target. */
    void retireInto(Region to) {
        synchronized (inbox) {
            retired = true;
            moveTasks(to, null);
        }
    }
}
