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
    /** True when STOP must remain held until unit end (stopAll); stopForTask alone may release earlier. */
    boolean stopPinned;
    /** True when holding a short lane; written under the gate lock, read lock-free by this thread at item end. */
    boolean shortLanes;
    long shortSince;
    public int releaseGen;
    Gate.Request waiting;
    /** True while waiting on a chunk so held resources are lent to Server-thread chunk steps. */
    boolean lending;
    boolean woken;

    /** Gate wait nanoseconds by Gate.Kind (written by this thread only; read lock-free for reports). */
    public final long[] waitNs = new long[Gate.Kind.values().length], waitServerNs = new long[Gate.Kind.values().length];
    public final long[] ownWhyNs = new long[5];
    /** Wait nanoseconds caused by the Server thread's window STOP (written by this thread only; excluded by StopRule). */
    public long windowHeldNs;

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
