package rustcore.free;

/** Added to LevelTicks (rustcore.mixin.free.RetiredTicksMixin): after the late install the original forwards to the RegionTicks. */
public interface RetiredTicks {
    void rustcore$retireTo(net.minecraft.world.ticks.LevelTicks<?> to);
}
