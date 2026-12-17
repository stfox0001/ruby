package rustcore.mixin.region;

import net.minecraft.world.scores.Score;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Why;

@Mixin(Score.class)
abstract class ScoreMixin {
    // 1.20.6: Score.setScore(int) became Score.value(int) (ScoreAccess.set calls it).
    @Inject(method = "value(I)V", at = @At("HEAD"))
    private void rustcore$setScore(CallbackInfo ci) {
        Phase.hold(Why.SCORE);
    }
}
