package rustcore.mixin.ordered;

import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Kind pathspec (part B): what NodeEvaluator.prepare sets, so a prediction prepares its own evaluator without the mob's
 * onPathfindingStart hook (Sniffer and mods override it). Applies only with kind pathspec on (OrderedPlugin, rule "PathSpec").
 */
@Mixin(NodeEvaluator.class)
public interface PathSpecEvaluatorAccess {
    @Accessor("level")
    void rustcore$setLevel(PathNavigationRegion level);

    @Accessor("mob")
    void rustcore$setMob(Mob mob);

    @Accessor("entityWidth")
    void rustcore$setWidth(int width);

    @Accessor("entityHeight")
    void rustcore$setHeight(int height);

    @Accessor("entityDepth")
    void rustcore$setDepth(int depth);
}
