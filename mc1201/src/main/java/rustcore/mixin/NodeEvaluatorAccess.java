package rustcore.mixin;

import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(NodeEvaluator.class)
public interface NodeEvaluatorAccess {
    @Accessor("level")
    PathNavigationRegion rustcore$level();

    @Accessor("mob")
    Mob rustcore$mob();

    @Accessor("entityWidth")
    int rustcore$width();

    @Accessor("entityHeight")
    int rustcore$height();

    @Accessor("entityDepth")
    int rustcore$depth();
}
