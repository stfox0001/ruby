package rustcore.mixin.free.optimod;

import java.util.Map;
import java.util.function.Function;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.ModLocks;

/**
 * In Control!'s RuleCache$CachePerWorld: its readers (getCount, getNpcCount, getCountPerMod) look into the same HashMaps that
 * addCountedMob changes, so every map access inside it takes ModLocks.IN_CONTROL too (reentrant: the writers already hold it
 * when InControlRuleCacheMixin calls them). See InControlRuleCacheMixin.
 */
@Pseudo
@Mixin(targets = "mcjty.incontrol.rules.support.RuleCache$CachePerWorld", remap = false)
abstract class InControlCachePerWorldMixin {
    @Redirect(method = "*", remap = false, at = @At(value = "INVOKE", target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;", remap = false))
    private Object rustcore$get(Map<Object, Object> map, Object key) {
        synchronized (ModLocks.IN_CONTROL) {
            return map.get(key);
        }
    }

    @Redirect(method = "*", remap = false,
        at = @At(value = "INVOKE", target = "Ljava/util/Map;getOrDefault(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", remap = false))
    private Object rustcore$getOrDefault(Map<Object, Object> map, Object key, Object fallback) {
        synchronized (ModLocks.IN_CONTROL) {
            return map.getOrDefault(key, fallback);
        }
    }

    @Redirect(method = "*", remap = false,
        at = @At(value = "INVOKE", target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;", remap = false))
    private Object rustcore$computeIfAbsent(Map<Object, Object> map, Object key, Function<Object, Object> make) {
        synchronized (ModLocks.IN_CONTROL) {
            return map.computeIfAbsent(key, make);
        }
    }

    @Redirect(method = "*", remap = false, at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", remap = false))
    private Object rustcore$put(Map<Object, Object> map, Object key, Object value) {
        synchronized (ModLocks.IN_CONTROL) {
            return map.put(key, value);
        }
    }

    @Redirect(method = "*", remap = false, at = @At(value = "INVOKE", target = "Ljava/util/Map;clear()V", remap = false))
    private void rustcore$clear(Map<Object, Object> map) {
        synchronized (ModLocks.IN_CONTROL) {
            map.clear();
        }
    }
}
