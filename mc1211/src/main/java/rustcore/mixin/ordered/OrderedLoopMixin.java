package rustcore.mixin.ordered;

import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.ordered.Ordered;

/**
 * Regions off (no -Druby.regions): the level's own entity loop gets the ordered window and the lockstep hash (plan 5.2, 9.4).
 * Applied by OrderedPlugin only when no region mode redirects this call itself (region.ServerLevelMixin calls Phase.run, which has
 * the same hook) and ordered is on or the hash is asked for. The original consumer ticks every entity in the original order.
 * Owner: part C.
 */
@Mixin(ServerLevel.class)
abstract class OrderedLoopMixin {
    @Redirect(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/entity/EntityTickList;forEach(Ljava/util/function/Consumer;)V"))
    private void rustcore$orderedEntities(EntityTickList list, Consumer<Entity> tick) {
        Ordered.walk((ServerLevel) (Object) this, list::forEach, tick);
    }
}
