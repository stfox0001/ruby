package rustcore.free;

import java.util.ArrayList;
import java.util.List;

/** Per-thread gate state: owned region, held resources (including STOP and lanes), and pending wait request.
 * One per pool thread and one for the Server thread; mutated only under the gate lock unless noted. */
public final class Ctx {
    public final String name;
    public final boolean server;
    Thread thread;
    Region own;
    final List<Gate.Res> held = new ArrayList<>();
    boolean inUnit;
    /** A STOP that must last until the unit ends (any Gate.stopAll); a STOP taken by Gate.stopForTask alone may be given back earlier (R5S). */
    boolean stopPinned;
    /** Item 23: holds a short lane (Gate.Lane.shortHold); read by this thread at each entity's end without the lock, set under it. */
    boolean shortLanes;
    /** Item 23: when it took its first short lane since it last gave them back. */
    long shortSince;
    /** defaults-perf: bumped whenever lanes leave this context other than by {@link Gate#releaseScoped} (unit end, short release). */
    public int releaseGen;
    Gate.Request waiting;
    /** True while waiting on a chunk so held resources are lent to Server-thread chunk steps. */
    boolean lending;
    boolean woken;

    /**
     * Item 12 (diagnosis): nanoseconds this thread waited in the gate, per Gate.Kind, and the part of it while the Server thread held a
     * region (a chunk step or a land change). Written by this thread only; read without a lock for the report.
     */
    public final long[] waitNs = new long[Gate.Kind.values().length], waitServerNs = new long[Gate.Kind.values().length];
    /** Item 12 (diagnosis): OWN waits by cause: 0 a STOP wanted (ordered park), 1 a Server thread step wants the region, 2 an ENTER wants it, 3 held by another thread, 4 other. */
    public final long[] ownWhyNs = new long[5];

    public Ctx(String name, boolean server) {
        this.name = name;
        this.server = server;
    }

    public Region own() {
        return own;
    }

    public boolean holdsStop() {
        for (Gate.Res r : held) if (r instanceof Gate.Stop) return true;
        return false;
    }

    @Override
    public String toString() {
        return name;
    }
}
