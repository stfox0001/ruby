package rustcore.free;

import java.util.ArrayList;
import java.util.List;

/**
 * What one thread is doing: its own region, the regions it entered, the STOP and the lanes it holds, and what it waits for.
 * One per pool thread (it keeps it when it takes another region) and one for the Server thread. Changed only under the gate's lock.
 */
public final class Ctx {
    public final String name;
    public final boolean server;
    Thread thread;
    /** The region whose tick this thread runs; null for the Server thread and between ticks. */
    Region own;
    /** Everything held, in the order taken. The STOP is in here too. */
    final List<Gate.Res> held = new ArrayList<>();
    /** True while inside a unit of the own region (the own region is then in {@link #held}). */
    boolean inUnit;
    /** A STOP that must last until the unit ends (any Gate.stopAll); a STOP taken by Gate.stopForTask alone may be given back earlier. */
    boolean stopPinned;
    /** Holds a short lane (Gate.Lane.shortHold); read by this thread at each entity's end without the lock, set under it. */
    boolean shortLanes;
    /** When it took its first short lane since it last gave them back. */
    long shortSince;
    /** Bumped whenever lanes leave this context other than by {@link Gate#releaseScoped} (unit end, short release). */
    public int releaseGen;
    /** Null while running. */
    Gate.Request waiting;
    /** While waiting for a chunk, all it holds is lent to the chunk steps of the Server thread. */
    boolean lending;
    /** Set by every wake-up of the gate; for counting grants that only the fallback re-check found. */
    boolean woken;

    /**
     * Nanoseconds this thread waited in the gate, per Gate.Kind, and the part of it while the Server thread held a
     * region (a chunk step or a land change). Written by this thread only; read without a lock for the report.
     */
    public final long[] waitNs = new long[Gate.Kind.values().length], waitServerNs = new long[Gate.Kind.values().length];
    /** OWN waits by cause: 0 a STOP wanted (ordered park), 1 a Server thread step wants the region, 2 an ENTER wants it, 3 held by another thread, 4 other. */
    public final long[] ownWhyNs = new long[5];
    /**
     * Nanoseconds this thread waited in the gate, any kind, because of the Server thread's window STOP
     * (asked or held). The region's running tick time for StopRule leaves only these out: every other wait (a lane, a chunk, another
     * region) still pushes the tick end back, which is what the window waits for. Written by this thread only.
     */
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
