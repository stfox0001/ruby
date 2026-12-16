package rustcore.free;

/**
 * Added to Level on Forge (rustcore.mixin.free.forge.LevelFreshMixin): Forge's fresh block entities that wait for their onLoad, which the
 * late install of free regions (LateStart) moves into the regions. Vanilla (Fabric) has no such lists.
 */
public interface FreshLists {
    /** A copy of the fresh and then the pending fresh block entities, in order. */
    java.util.List<net.minecraft.world.level.block.entity.BlockEntity> rustcore$fresh();

    void rustcore$clearFresh();
}
