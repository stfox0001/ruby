package rustcore.region;

/** Added to every entity: who ticks it in which phase. */
public interface Owned {
    void rustcore$own(int phase, int region, boolean serial, double reach);

    int rustcore$phase();

    int rustcore$region();

    /** Left for the server thread, after the regions. */
    boolean rustcore$serial();

    /** This far around the entity everything belongs to its region. */
    double rustcore$reach();

    /** Game time until which it stays with the server thread, because it touched another region. */
    long rustcore$serialUntil();

    void rustcore$serialUntil(long time);

    /** Cells: smoothed tick time of this entity in nanoseconds, 0 before it was measured. Written only by the thread that ticks it. */
    float rustcore$cost();

    void rustcore$cost(float nanos);
}
