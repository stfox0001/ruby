package rustcore.mixin.free.optimod;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The writers of In Control!'s package-private RuleCache$CachePerWorld, so InControlRuleCacheMixin can call them under its lock. */
@Pseudo
@Mixin(targets = "mcjty.incontrol.rules.support.RuleCache$CachePerWorld", remap = false)
public interface InControlCacheAccess {
    @Invoker(value = "addCountedMob", remap = false)
    void rustcore$addCountedMob(Entity entity);

    @Invoker(value = "removeCountedMob", remap = false)
    boolean rustcore$removeCountedMob(Entity entity);

    @Invoker(value = "count", remap = false)
    void rustcore$count(LevelAccessor level);

    @Invoker(value = "setDirtyCounter", remap = false)
    void rustcore$setDirtyCounter(int counter);
}
