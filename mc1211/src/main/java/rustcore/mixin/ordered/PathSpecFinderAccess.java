package rustcore.mixin.ordered;

import net.minecraft.world.level.pathfinder.PathFinder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Kind pathspec (part B): the node limit of a finder. Applies only with kind pathspec on. */
@Mixin(PathFinder.class)
public interface PathSpecFinderAccess {
    @Accessor("maxVisitedNodes")
    int rustcore$maxVisitedNodes();
}
