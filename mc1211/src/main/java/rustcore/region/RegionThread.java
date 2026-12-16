package rustcore.region;

import java.util.function.Consumer;
import net.minecraft.world.entity.Entity;
import rustcore.BoxTable;
import rustcore.Crowd;

/** Ticks regions. In the thread group of the server, or Forge would take it for a client thread. */
public final class RegionThread extends Thread {
    public Region region;
    /** Where the mob search writes its answer. */
    public final BoxTable.Rows rows = new BoxTable.Rows();
    public final Crowd.Counts crowd = new Crowd.Counts();
    private final Gate gate;

    RegionThread(Gate gate, int number) {
        super(rustcore.Platform.get().serverThreadGroup(), "Server region worker " + number);
        this.gate = gate;
        setDaemon(true);
        setContextClassLoader(Thread.currentThread().getContextClassLoader());
    }

    @Override
    public void run() {
        try {
            for (Region next; (next = gate.take()) != null; ) {
                Consumer<Entity> tick = gate.tick;
                next.thread = this;
                region = next;
                next.tickAll(tick);
                region = null;
                gate.done(next);
            }
        } finally {
            rows.free();
        }
    }
}
