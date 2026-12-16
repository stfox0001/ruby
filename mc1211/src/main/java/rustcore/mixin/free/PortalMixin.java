package rustcore.mixin.free;

import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.RelativeMovement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * Part 1e (plan section 8, dimension change in step 1) for 1.21, the paths that do not start in changeDimension (the loader mixins
 * free.fabric.DimensionMixin and free.fabric.PlayerDimensionMixin stop there). Vanilla code only, so one mixin for every loader.
 */
@Mixin(Entity.class)
abstract class PortalMixin {
    /**
     * The portal destination is computed before changeDimension (Entity.handlePortal): the Nether portal searches and builds a portal in
     * the other level, the End portal places the obsidian platform there, the End gateway generates chunks and builds a gateway far away.
     * 1.20.1 did all of it inside changeDimension, after its stopAll; now the stopAll comes before the search.
     */
    @Inject(method = "handlePortal", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/PortalProcessor;getPortalDestination(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/world/level/portal/DimensionTransition;"))
    private void rustcore$stopForPortal(CallbackInfo ci) {
        Threads.stopAll("dimension");
    }

    /** Across levels this teleport (/tp of entities) creates the copy in the other level itself, without changeDimension. */
    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDLjava/util/Set;FF)Z", at = @At("HEAD"))
    private void rustcore$stopForTeleport(ServerLevel level, double x, double y, double z, Set<RelativeMovement> relative, float yRot, float xRot,
                                          CallbackInfoReturnable<Boolean> cir) {
        if (level != ((Entity) (Object) this).level()) Threads.stopAll("dimension");
    }
}
