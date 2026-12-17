package rustcore.free;

/**
 * DistanceManager's queue of player ticket changes (addPlayer/removePlayer) that could not run where they were called
 * (rustcore.mixin.free.PlayerTicketMixin): on a region thread, or, in modded mode, anywhere while region threads may run
 * ({@link Global#playerTrackersFree}). The window empties it on the Server thread with every region held (FreeLevel.windowBegin).
 */
public interface PlayerTicketQueue {
    /** Runs the queued changes in order, if the current thread may change the player trackers now; otherwise does nothing. */
    void rustcore$drainPlayers();
}
