package rustcore.free;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;

/** One server tick. Only the server opens levels and drains handoffs, after joining their workers. */
public final class TickRound {
    private final ConcurrentLinkedQueue<Runnable> handoffs = new ConcurrentLinkedQueue<>();
    private boolean sampled;
    private boolean running;
    private int serial;

    public void begin() {
        sampled = false;
    }

    /** Sample after Carpet has advanced its step counter, never in the outer server loop. */
    public boolean running(BooleanSupplier sample) {
        if (!sampled) {
            running = sample.getAsBoolean();
            sampled = true;
        }
        return running;
    }

    /** One entity walk across all regions of a level. A later level gets a fresh walk. */
    public int nextLevel() {
        return ++serial;
    }

    /** Keep servicing chunk work until every region has returned its permit. */
    public void awaitLevel(Gate gate, BooleanSupplier done, Runnable serve) {
        while (!done.getAsBoolean()) serve.run();
        gate.windowPark(true);
        if (!gate.tryTakeAll()) throw new IllegalStateException("[free] Region work still unfinished in level; waits: " + gate.waits());
    }

    public void handOff(Runnable action) {
        handoffs.add(action);
    }

    public void finishLevel() {
        Runnable action;
        while ((action = handoffs.poll()) != null) action.run();
    }
}
