package rustcore.mixin.free.optimod;

import java.util.Map;
import java.util.function.Function;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.ModLocks;

/**
 * In Control! 9.4.x (DeceasedCraft): RuleCache keeps per-dimension mob counts in plain HashMaps and int fields. Its
 * EntityJoinLevelEvent handler adds every new mob, so natural spawning on two region threads at once modified the same
 * HashMap (ConcurrentModificationException in CachePerWorld.addCountedMob, DeceasedCraft). Only RuleCache itself
 * calls into its package-private CachePerWorld, so its writers (add, remove, recount, dirty counter) and RuleCache's own map
 * run under ModLocks.IN_CONTROL; InControlCachePerWorldMixin guards the readers' map accesses. One thread at a time changes the
 * counts, as without regions. Nothing inside the lock waits for anything else (no event, chunk access or callback), so it cannot
 * take part in a deadlock. Without the mod these mixins have no target (they are @Pseudo).
 */
@Pseudo
@Mixin(targets = "mcjty.incontrol.rules.support.RuleCache", remap = false)
abstract class InControlRuleCacheMixin {
    @Redirect(method = "*", remap = false, at = @At(value = "INVOKE", target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;", remap = false))
    private Object rustcore$get(Map<Object, Object> map, Object key) {
        synchronized (ModLocks.IN_CONTROL) {
            return map.get(key);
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

    @Redirect(method = "*", remap = false,
        at = @At(value = "INVOKE", target = "Lmcjty/incontrol/rules/support/RuleCache$CachePerWorld;addCountedMob(Lnet/minecraft/world/entity/Entity;)V", remap = false))
    private void rustcore$add(@Coerce Object cache, Entity entity) {
        synchronized (ModLocks.IN_CONTROL) {
            ((InControlCacheAccess) cache).rustcore$addCountedMob(entity);
        }
    }

    @Redirect(method = "*", remap = false,
        at = @At(value = "INVOKE", target = "Lmcjty/incontrol/rules/support/RuleCache$CachePerWorld;removeCountedMob(Lnet/minecraft/world/entity/Entity;)Z", remap = false))
    private boolean rustcore$remove(@Coerce Object cache, Entity entity) {
        synchronized (ModLocks.IN_CONTROL) {
            return ((InControlCacheAccess) cache).rustcore$removeCountedMob(entity);
        }
    }

    @Redirect(method = "*", remap = false,
        at = @At(value = "INVOKE", target = "Lmcjty/incontrol/rules/support/RuleCache$CachePerWorld;count(Lnet/minecraft/world/level/LevelAccessor;)V", remap = false))
    private void rustcore$count(@Coerce Object cache, LevelAccessor level) {
        synchronized (ModLocks.IN_CONTROL) {
            ((InControlCacheAccess) cache).rustcore$count(level);
        }
    }

    @Redirect(method = "*", remap = false,
        at = @At(value = "INVOKE", target = "Lmcjty/incontrol/rules/support/RuleCache$CachePerWorld;setDirtyCounter(I)V", remap = false))
    private void rustcore$dirty(@Coerce Object cache, int counter) {
        synchronized (ModLocks.IN_CONTROL) {
            ((InControlCacheAccess) cache).rustcore$setDirtyCounter(counter);
        }
    }
}
