package rustcore.mixin.region;

import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.Scoreboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** One for the whole server. Reading teams stays free, because all changes a mob can cause are here and in Score. The rest needs a command. */
@Mixin(Scoreboard.class)
abstract class ScoreboardMixin {
    @Inject(method = "getOrCreatePlayerScore", at = @At("HEAD"))
    private void rustcore$score(CallbackInfoReturnable<ScoreAccess> cir) {
        Phase.hold(Why.SCORE);
    }

    // 1.20.6: resetPlayerScore became resetAllPlayerScores and resetSinglePlayerScore.
    @Inject(method = {"resetAllPlayerScores", "resetSinglePlayerScore"}, at = @At("HEAD"), require = 2)
    private void rustcore$resetScore(CallbackInfo ci) {
        Phase.hold(Why.SCORE);
    }

    @Inject(method = "addPlayerToTeam", at = @At("HEAD"))
    private void rustcore$joinTeam(CallbackInfoReturnable<Boolean> cir) {
        Phase.hold(Why.SCORE);
    }

    @Inject(method = "removePlayerFromTeam(Ljava/lang/String;Lnet/minecraft/world/scores/PlayerTeam;)V", at = @At("HEAD"))
    private void rustcore$leaveTeam(CallbackInfo ci) {
        Phase.hold(Why.SCORE);
    }
}
