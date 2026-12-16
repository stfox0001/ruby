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
 * 1.21.1 (GCA 2.12.10, inner jar gugle-carpet-addition-mc1.21.1): the class moved to tools.player.FakePlayerAutoFish; autoFish(Player)
 * and its two List.add calls on GcaExtension.PLAN_FUNCTION are unchanged, and GCA's ServerLevelMixin tick hook still walks the list.
 */
@Pseudo
@Mixin(targets = "dev.dubhe.gugle.carpet.tools.player.FakePlayerAutoFish", remap = false)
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
