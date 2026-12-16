package rustcore.mixin.region;

import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.entity.raid.Raids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

@Mixin(Raids.class)
abstract class RaidsMixin {
    @Inject(method = "createOrExtendRaid", at = @At("HEAD"))
    private void rustcore$newRaid(CallbackInfoReturnable<Raid> cir) {
        Phase.hold(Why.RAID);
    }
}
