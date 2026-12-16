package rustcore.mixin.free;

import net.minecraft.world.level.storage.PrimaryLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.GameJump;
import rustcore.free.RegionData;

/** Plan section 7: a region tick sees its own game time; everybody else the real one. */
@Mixin(PrimaryLevelData.class)
abstract class GameTimeMixin {
    @Shadow
    private long gameTime;

    /**
     * @author rustcore
     * @reason region clocks; a tiny getter, an injection would cost a callback object per call
     */
    @Overwrite
    public long getGameTime() {
        RegionData d = RegionData.current();
        return d == null ? gameTime : d.shown();
    }

    /** Any set other than the level's own +1 per tick moves the region clocks with it (GameJump), as the original's one clock moves. */
    @Inject(method = "setGameTime", at = @At("HEAD"))
    private void rustcore$jump(long time, CallbackInfo ci) {
        GameJump.set(this, gameTime, time);
    }
}
