package rustcore.free;

/** Locks of per-mod fixes (mixin.free.optimod) that more than one mixin class shares. Mixin classes cannot hold them themselves. */
public final class ModLocks {
    /** In Control! RuleCache and its CachePerWorld (InControlRuleCacheMixin, InControlCachePerWorldMixin). */
    public static final Object IN_CONTROL = new Object();

    private ModLocks() {}
}
