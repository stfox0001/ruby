package rustcore.free;

/** Added to Entity by rustcore.mixin.free.EntityMixin. */
public interface FreeEntity {
    /** The region whose entity list holds this entity, or null when it is in no tick list. */
    RegionData rustcore$zone();

    void rustcore$zone(RegionData zone);

    /** Server tick in which a region loop last ticked it (never twice in one server tick). */
    int rustcore$looped();

    void rustcore$looped(int tick);
}
