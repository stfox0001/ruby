package rustcore.mixin.free;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.List;
import java.util.Queue;
import java.util.function.BiConsumer;
import net.minecraft.world.ticks.LevelTicks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LevelTicks.class)
public interface LevelTicksAccess {
    @Accessor("chunkScheduleUpdater")
    BiConsumer<?, ?> rustcore$chunkScheduleUpdater();

    @Accessor("allContainers")
    Long2ObjectMap<?> rustcore$containers();

    @Accessor("alreadyRunThisTick")
    List<?> rustcore$alreadyRun();

    @Accessor("toRunThisTick")
    Queue<?> rustcore$toRun();
}
