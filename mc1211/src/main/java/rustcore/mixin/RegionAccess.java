package rustcore.mixin;

import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The "center" is in fact the first chunk. */
@Mixin(PathNavigationRegion.class)
public interface RegionAccess {
    @Accessor("chunks")
    ChunkAccess[][] rustcore$chunks();

    @Accessor("centerX")
    int rustcore$x();

    @Accessor("centerZ")
    int rustcore$z();
}
