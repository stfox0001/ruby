package rustcore.mixin.ordered;

import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Kind pathspec (part B): what NodeEvaluator.prepare sets, so a prediction prepares its own evaluator without the mob's
 * onPathfindingStart hook (Sniffer and mods override it). Applies only with kind pathspec on (OrderedPlugin, rule "PathSpec").
 * 1.20.6: prepare sets {@code currentContext = new PathfindingContext(region, mob)} instead of a level field.
 */
@Mixin(NodeEvaluator.class)
public interface PathSpecEvaluatorAccess {
    @Accessor("currentContext")
    void rustcore$setContext(PathfindingContext context);

    @Accessor("mob")
    void rustcore$setMob(Mob mob);

    @Accessor("entityWidth")
    void rustcore$setWidth(int width);

    @Accessor("entityHeight")
    void rustcore$setHeight(int height);

    @Accessor("entityDepth")
    void rustcore$setDepth(int depth);
}
