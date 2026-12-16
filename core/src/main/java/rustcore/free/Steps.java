package rustcore.free;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

/**
 * The chunk steps (plan section 4). Any thread may add; only the Server thread runs them, first in first out per section, with the owner
 * looked up when a step runs. A step never overtakes an older one of its section, so a waiter also waits for the older steps of its
 * section; the gate counts those waits as edges when it looks for circles. The queues are guarded by the gate's lock.
 */
public final class Steps {
    private final Map<Long, ArrayDeque<Gate.Step>> bySection = new LinkedHashMap<>();
    private Gate gate;
    private volatile Thread server;
    /** Steps in the queues; read without the lock for a quick "nothing to do". */
    private volatile int queued;

    void gateIs(Gate gate) {
        this.gate = gate;
    }

    /** Called on the Server thread before anything else. */
    public void serverIs(Thread thread) {
        server = thread;
    }

    public void add(Gate.Step step) {
        synchronized (gate) {
            gate.prepare(step);
            bySection.computeIfAbsent(step.section, k -> new ArrayDeque<>()).add(step);
            queued++;
        }
        Thread s = server;
        if (s != null) LockSupport.unpark(s);
    }

    /** Server thread: runs the oldest steps of each section as long as they can enter. Returns how many ran. */
    public int poll(Gate gate) {
        return poll(gate, null);
    }

    /** As above; mate is another context of the Server thread that the steps may pass (part 1d, see Gate.tryStep). */
    public int poll(Gate gate, Ctx mate) {
        if (queued == 0) return 0;
        List<ArrayDeque<Gate.Step>> queues;
        synchronized (gate) {
            queues = new ArrayList<>(bySection.values());
        }
        int ran = 0;
        for (ArrayDeque<Gate.Step> queue : queues) {
            while (true) {
                // The oldest step that is not running: a step whose body polls again (managedBlock) stays queued until it ends, and
                // must not run twice; the steps behind it may run inside it, as nested tasks do in vanilla's pollTask.
                Gate.Step head = null;
                synchronized (gate) {
                    for (Gate.Step s : queue) {
                        if (!s.running) {
                            head = s;
                            break;
                        }
                    }
                }
                if (head == null || !gate.tryStep(head, mate)) break;
                ran++;
            }
        }
        return ran;
    }

    /**
     * Server thread: runs the step at once if no older step of its section waits and its owner can be entered now; otherwise queues
     * it behind them. True if it ran.
     */
    public boolean runOrQueue(Gate.Step step, Ctx mate) {
        boolean older;
        synchronized (gate) {
            older = bySection.containsKey(step.section);
        }
        if (!older && gate.tryStep(step, mate)) return true;
        add(step);
        return false;
    }

    /** Under the gate's lock: the step is done. */
    void finished(Gate.Step step) {
        ArrayDeque<Gate.Step> queue = bySection.get(step.section);
        if (queue == null) return;
        if (queue.remove(step)) queued--;
        if (queue.isEmpty()) bySection.remove(step.section);
    }

    /** Under the gate's lock: the steps a step waits for, oldest first, ending with the step itself. */
    List<Gate.Step> upTo(Gate.Step step) {
        List<Gate.Step> out = new ArrayList<>();
        ArrayDeque<Gate.Step> queue = bySection.get(step.section);
        if (queue == null) return out;
        for (Gate.Step s : queue) {
            out.add(s);
            if (s == step) break;
        }
        return out;
    }

    /** Under the gate's lock: every step queued for this section, oldest first (a copy). */
    List<Gate.Step> queued(long section) {
        ArrayDeque<Gate.Step> queue = bySection.get(section);
        return queue == null ? new ArrayList<>() : new ArrayList<>(queue);
    }

    public int pending() {
        synchronized (gate) {
            int n = 0;
            for (ArrayDeque<Gate.Step> q : bySection.values()) n += q.size();
            return n;
        }
    }
}
