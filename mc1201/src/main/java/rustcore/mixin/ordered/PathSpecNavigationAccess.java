package rustcore.mixin.ordered;

import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.pathfinder.PathFinder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Kind pathspec (part B): the finder and node multiplier that PathNavigation.createPath uses. Applies only with kind pathspec on. */
@Mixin(PathNavigation.class)
public interface PathSpecNavigationAccess {
    @Accessor("pathFinder")
    PathFinder rustcore$finder();

    @Accessor("maxVisitedNodesMultiplier")
    float rustcore$multiplier();
}
