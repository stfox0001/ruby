package rustcore.free;

/** Implemented by MinecraftServer (rustcore.mixin.free.ServerLoopMixin): the measured tick time also counts the region ticks. */
public interface ServerTimes {
    /** Adds time spent after tickServer to the time tickServer measured for this tick. */
    void rustcore$addTickTime(long nanos);

    /** The tick count of the server itself (getTickCount answers the region count on region threads). */
    int rustcore$tickCountField();

    /**
     * Item 10: the Server thread waits for regions that are still working: moves the original's next-tick time up to at most
     * {@code behindMs} behind now, so the vanilla ServerWatchdog (max-tick-time) does not end a server that is making progress.
     */
    void rustcore$keepAlive(long behindMs);
}
