package rustcore.free;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

/** Per-section FIFO queue of chunk steps, guarded by Gate's lock. Any thread may add; only the Server thread polls them.
 * Newer steps wait behind older ones in the same section so Gate includes those edges in deadlock detection. */
public final class Steps {
    private final Map<Long, ArrayDeque<Gate.Step>> bySection = new LinkedHashMap<>();
    private Gate gate;
    private volatile Thread server;
    private volatile int queued;

    void gateIs(Gate gate) {
        this.gate = gate;
    }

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

    public int poll(Gate gate) {
        return poll(gate, null);
    }

    /** Server thread: runs oldest runnable steps per section; mate is an alternate Server context allowed to pass. */
    public int poll(Gate gate, Ctx mate) {
        if (queued == 0) return 0;
        List<ArrayDeque<Gate.Step>> queues;
        synchronized (gate) {
            queues = new ArrayList<>(bySection.values());
        }
        int ran = 0;
        for (ArrayDeque<Gate.Step> queue : queues) {
            while (true) {
                // Skip running steps (e.g. re-entrant managedBlock) so a step never runs twice while nested steps behind it may proceed.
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

    /** Server thread: runs immediately if no older step is queued for its section and the owner is enterable, else queues. */
    public boolean runOrQueue(Gate.Step step, Ctx mate) {
        boolean older;
        synchronized (gate) {
            older = bySection.containsKey(step.section);
        }
        if (!older && gate.tryStep(step, mate)) return true;
        add(step);
        return false;
    }

    /** Caller must hold Gate's lock. */
    void finished(Gate.Step step) {
        ArrayDeque<Gate.Step> queue = bySection.get(step.section);
        if (queue == null) return;
        if (queue.remove(step)) queued--;
        if (queue.isEmpty()) bySection.remove(step.section);
    }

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
