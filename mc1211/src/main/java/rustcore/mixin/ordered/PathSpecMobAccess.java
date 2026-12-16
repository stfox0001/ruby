package rustcore.mixin.ordered;

import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Kind pathspec (part B): a mob's goals, to find a running MeleeAttackGoal. Applies only with kind pathspec on. */
@Mixin(Mob.class)
public interface PathSpecMobAccess {
    @Accessor("goalSelector")
    GoalSelector rustcore$goals();
}
