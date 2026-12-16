package rustcore.mixin.region;

import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.region.Phase;

/**
 * The entity loop of the barrier prototype. A class of its own so that free regions with cells (Hooks.CELLS_IN_FREE) can have the other
 * prototype hooks without it: there the free regions replace the same call.
 */
@Mixin(ServerLevel.class)
abstract class ServerLevelPhaseMixin {
    /** Keeps the original consumer, and with it all that mods do in there. */
    @Redirect(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/entity/EntityTickList;forEach(Ljava/util/function/Consumer;)V"))
    private void rustcore$entities(EntityTickList list, Consumer<Entity> tick) {
        Phase.run((ServerLevel) (Object) this, list, tick);
    }
}
