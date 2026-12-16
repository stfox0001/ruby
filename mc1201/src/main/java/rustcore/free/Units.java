package rustcore.free;

/** Runs one unit of the gate for the region whose tick the caller runs: the Server thread in mode window, a pool thread in mode free. */
interface Units {
    void unit(Runnable body);
}
