package rustcore.free;


/** Added to LevelChunkTicks by rustcore.mixin.free.ChunkTicksMixin: which level and section it belongs to, for the owner's clock. */
public interface FreeTicks {
    void rustcore$owner(FreeLevel level, long section);

    FreeLevel rustcore$level();
}
