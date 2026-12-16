package rustcore.mixin.region;

import net.minecraft.world.entity.raid.Raid;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

/** Raiders which already are in a raid tick on the server thread. These are the ways into and around a raid for everybody else. */
@Mixin(Raid.class)
abstract class RaidMixin {
    @Inject(method = "joinRaid", at = @At("HEAD"))
    private void rustcore$join(CallbackInfo ci) {
        Phase.hold(Why.RAID);
    }

    @Inject(method = "removeFromRaid", at = @At("HEAD"))
    private void rustcore$leaveRaid(CallbackInfo ci) {
        Phase.hold(Why.RAID);
    }

    @Inject(method = "addHeroOfTheVillage", at = @At("HEAD"))
    private void rustcore$hero(CallbackInfo ci) {
        Phase.hold(Why.RAID);
    }

    @Inject(method = "setLeader", at = @At("HEAD"))
    private void rustcore$leader(CallbackInfo ci) {
        Phase.hold(Why.RAID);
    }

    @Inject(method = "removeLeader", at = @At("HEAD"))
    private void rustcore$noLeader(CallbackInfo ci) {
        Phase.hold(Why.RAID);
    }

    @Inject(method = "updateBossbar", at = @At("HEAD"))
    private void rustcore$bossbar(CallbackInfo ci) {
        Phase.hold(Why.RAID);
    }
}
