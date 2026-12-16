package rustcore.region;

/**
 * Whether an entity is tracked by its level (between EntityCallbacks.onTrackingStart and onTrackingEnd): put on Entity by
 * rustcore.mixin.region.TrackedMixin, set by TrackingMixin, the same on Forge and Fabric. Forge's own isAddedToWorld is not used: it is
 * set only when an entity is added or loaded, so it stays false after a section goes tracked, hidden and tracked again.
 */
public interface Tracked {
    boolean rustcore$tracked();

    void rustcore$setTracked(boolean tracked);
}
