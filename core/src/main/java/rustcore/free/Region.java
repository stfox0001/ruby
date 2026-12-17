package rustcore.free;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One group's land: its sections with their parts, its clocks and its inbox of tasks. A region keeps its data when it changes threads.
 * Parts are touched only by whoever may touch the region (see {@link Gate}); the inbox has its own small lock.
 */
public final class Region extends Gate.Res {
    /** A task for one position, numbered so that tests can count them. */
    public record Task(long number, long section, Object payload) {}

    public final int id;
    public final boolean isVoid;
    final Clock.Own clock;
    final Map<Long, Part> parts = new HashMap<>();
    /** Waiting tasks by section, each in arrival order. VOID can hold many, so moving one section must not touch the others. */
    private final Map<Long, ArrayDeque<Task>> inbox = new java.util.LinkedHashMap<>();
    private int waiting;
    /** The game's data of this region (rustcore.free.RegionData); null in the offline model. */
    public Object game;
    /** Set when merged away or ended; a sender that finds it looks up the owner again. */
    volatile boolean retired;
    /**
     * ISOLATE (-Druby.isolate=on): its tick threw and it was stopped alone. It never ticks again (Gate.beginTick), never merges
     * (Land.add leaves it out) and its parts that split off stay frozen; its land goes only as its chunks unload.
     */
    private volatile boolean frozen;

    // Under the gate's lock.
    int serverWants, enterWants;
    boolean behind, ticking;
    /** Its tick threw and has not ended yet (Gate.endUnitFailed, Gate.failing; cleared by endTick). */
    boolean failing;
    /** Volatile so that the scheduler can skip a parked region without the gate lock (beginTick decides under the lock). */
    volatile boolean parkWanted;
    /**
     * Safe points inside units: who waits for this region now, as Gate.WANT_* bits (a STOP that
     * parks it, an ENTER, a Server thread step that holds it back). Written only under the gate's lock (Gate.want, whenever stopWanted,
     * enterWants, serverWants, parkWanted, ticking or behind change); read without it by the region's own thread at the end of each item,
     * so a region nobody waits for pays one volatile read per item. A stale value only costs a lock: Gate.yieldUnit decides again under it.
     */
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

    /** ISOLATE: by the thread whose tick of this region threw, before its tick ends (so the next window sees it). */
    public void freeze() {
        frozen = true;
    }

    /** Set by the scheduler: this region is behind its ideal start, so it parks first at a STOP. */
    public void behind(Gate gate, boolean value) {
        synchronized (gate) {
            if (behind == value) return;
            behind = value;
            gate.changed();
        }
    }

    /** Adds a task if this region still owns the section; false means: look up the owner again. */
    boolean offer(Task t, Land land) {
        synchronized (inbox) {
            if (retired || land.owner(t.section()) != this) return false;
            inbox.computeIfAbsent(t.section(), k -> new ArrayDeque<>()).add(t);
            waiting++;
            return true;
        }
    }

    /** The region's own thread takes all waiting tasks at the start of its tick. */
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

    /**
     * Server thread, holding both: moves the tasks of the given sections (all if null) to another region. Tasks moved are older than any
     * the other region already has for the same section (it got the section just now), so they go first.
     */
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

    /** Server thread: no new task may come in any more; everything is moved to the given region first. */
    void retireInto(Region to) {
        synchronized (inbox) {
            retired = true;
            moveTasks(to, null);
        }
    }
}
