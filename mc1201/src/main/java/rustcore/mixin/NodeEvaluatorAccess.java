package rustcore.mixin;

import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(NodeEvaluator.class)
public interface NodeEvaluatorAccess {
    /**
     * 1.20.6: prepare no longer keeps the PathNavigationRegion in a field; it makes {@code currentContext = new PathfindingContext(region, mob)},
     * whose level() is that region. Null outside prepare/done.
     */
    @Accessor("currentContext")
    PathfindingContext rustcore$context();

    @Accessor("mob")
    Mob rustcore$mob();

    @Accessor("entityWidth")
    int rustcore$width();

    @Accessor("entityHeight")
    int rustcore$height();

    @Accessor("entityDepth")
    int rustcore$depth();
}
