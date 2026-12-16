package rustcore.mixin.free.optimod;

import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * G1, GCA (gugle-carpet-addition 2.7.0) fakePlayerAutoFish: FakePlayerAutoFish.autoFish, called when a fake player's hook catches (its
 * entity tick, so on region threads), adds two planned actions to the static ArrayList GcaExtension.planFunction. Regions add at once.
 * Each add takes the list's lock. The list is walked and pruned by GCA's ServerLevel.tick hook, which runs in the window (regions held),
 * as before. -Druby.free.gcaAutoFish=off. Without GCA this mixin has no target (it is @Pseudo).
 */
@Pseudo
@Mixin(targets = "dev.dubhe.gugle.carpet.tools.FakePlayerAutoFish", remap = false)
abstract class GcaAutoFishMixin {
    @Redirect(method = "autoFish", remap = false, require = 0,
        at = @At(value = "INVOKE", target = "Ljava/util/List;add(Ljava/lang/Object;)Z", remap = false))
    private static boolean rustcore$plan(List<Object> plans, Object plan) {
        if (!rustcore.free.Threads.GCA_AUTO_FISH) return plans.add(plan);
        synchronized (plans) {
            return plans.add(plan);
        }
    }
}
