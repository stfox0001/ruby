package rustcore.mixin.ordered;

import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Kind pathspec (part B): when MeleeAttackGoal will look for a new path. Applies only with kind pathspec on. */
@Mixin(MeleeAttackGoal.class)
public interface PathSpecMeleeAccess {
    @Accessor("ticksUntilNextPathRecalculation")
    int rustcore$recalculation();

    @Accessor("pathedTargetX")
    double rustcore$pathedX();

    @Accessor("pathedTargetY")
    double rustcore$pathedY();

    @Accessor("pathedTargetZ")
    double rustcore$pathedZ();
}
