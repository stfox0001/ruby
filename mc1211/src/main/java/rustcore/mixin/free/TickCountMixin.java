package rustcore.mixin.free;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import rustcore.free.RegionData;

/** Plan section 7: a region tick sees its own tick count (Mob chooses full AI ticks by its parity); everybody else the real one. */
@Mixin(MinecraftServer.class)
abstract class TickCountMixin {
    @Shadow
    private int tickCount;

    /**
     * @author rustcore
     * @reason region clocks; a tiny getter, an injection would cost a callback object per call
     */
    @Overwrite
    public int getTickCount() {
        RegionData d = RegionData.current();
        return d == null ? tickCount : d.count();
    }
}
