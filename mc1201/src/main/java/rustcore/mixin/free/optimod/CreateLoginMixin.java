package rustcore.mixin.free.optimod;

import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.mods.RailIndex;

/** Waiting railway packets (CreateGraphSyncMixin) go out before the full railways of a joining player. */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.GlobalRailwayManager", remap = false)
abstract class CreateLoginMixin {
    @Unique private static java.lang.reflect.Field rustcore$sync;

    @Inject(method = "playerLogin", at = @At("HEAD"), remap = false)
    private void rustcore$first(Player player, CallbackInfo ci) throws ReflectiveOperationException {
        if (rustcore$sync == null) rustcore$sync = getClass().getField("sync");
        if (rustcore$sync.get(this) instanceof RailIndex.Sync s) s.rustcore$sendAll();
    }
}
