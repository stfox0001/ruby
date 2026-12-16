package rustcore.mixin.free.optimod;

import java.util.LinkedHashMap;
import java.util.Objects;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;

/**
 * Optimisation plan item 6, CreateLazyTick 2.4.9 (cdr): the recipe caches of RecipeCacheTool are plain LinkedHashMaps with an eviction
 * rule ($1 CAN_FILL_CACHE and $2 AMOUNT_CACHE of the spout, $3 CrafterRecipeCache of the mechanical crafter, access ordered). Crafters
 * and spouts of several regions use them at once, so every call takes the map's lock. The mod asks containsKey and then get; if another
 * region evicted the key in between, get would answer null (crafter: "no recipe", spout: unboxing NPE). So a containsKey that finds the
 * key remembers the value for the next get of the same thread, which then gives what a single thread would have got. For the access
 * ordered crafter map containsKey moves the key to the end as the following get does in the original; the order is the same.
 * Without the mod this mixin has no target (it is @Pseudo).
 */
@Pseudo
@Mixin(targets = {
    "net.pinkcats.createlazytick.helper.RecipeCacheTool$1",
    "net.pinkcats.createlazytick.helper.RecipeCacheTool$2",
    "net.pinkcats.createlazytick.helper.RecipeCacheTool$3"}, remap = false)
abstract class LazyTickCacheMixin extends LinkedHashMap<Object, Object> {
    @Unique
    private final ThreadLocal<Object[]> rustcore$checked = new ThreadLocal<>();

    @Override
    public synchronized boolean containsKey(Object key) {
        if (!super.containsKey(key)) return false;
        rustcore$checked.set(new Object[] {key, super.get(key)});
        return true;
    }

    @Override
    public synchronized Object get(Object key) {
        Object v = super.get(key);
        Object[] checked = rustcore$checked.get();
        if (checked != null) {
            rustcore$checked.remove();
            if (v == null && Objects.equals(checked[0], key)) v = checked[1];
        }
        return v;
    }

    @Override
    public synchronized Object put(Object key, Object value) {
        return super.put(key, value);
    }

    @Override
    public synchronized Object remove(Object key) {
        return super.remove(key);
    }

    @Override
    public synchronized void clear() {
        super.clear();
    }

    @Override
    public synchronized int size() {
        return super.size();
    }
}
