package rustcore.mixin.region;

import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Owned;
import rustcore.region.Phase;
import rustcore.region.Why;

@Mixin(Entity.class)
abstract class EntityMixin implements Owned {
    @Unique
    private int rustcore$phase, rustcore$region;
    @Unique
    private boolean rustcore$serial;
    @Unique
    private double rustcore$reach;
    @Unique
    private long rustcore$serialUntil;
    @Unique
    private float rustcore$cost;

    @Override
    public void rustcore$own(int phase, int region, boolean serial, double reach) {
        rustcore$phase = phase;
        rustcore$region = region;
        rustcore$serial = serial;
        rustcore$reach = reach;
    }

    @Override
    public int rustcore$phase() {
        return rustcore$phase;
    }

    @Override
    public int rustcore$region() {
        return rustcore$region;
    }

    @Override
    public boolean rustcore$serial() {
        return rustcore$serial;
    }

    @Override
    public double rustcore$reach() {
        return rustcore$reach;
    }

    @Override
    public long rustcore$serialUntil() {
        return rustcore$serialUntil;
    }

    @Override
    public void rustcore$serialUntil(long time) {
        rustcore$serialUntil = time;
    }

    @Override
    public float rustcore$cost() {
        return rustcore$cost;
    }

    @Override
    public void rustcore$cost(float nanos) {
        rustcore$cost = nanos;
    }

    @Inject(method = "setPosRaw", at = @At("HEAD"))
    private void rustcore$move(double x, double y, double z, CallbackInfo ci) {
        Phase.move((Entity) (Object) this, x, z);
    }

    @Inject(method = "setRemoved", at = @At("HEAD"))
    private void rustcore$discard(CallbackInfo ci) {
        Phase.change(Why.DISCARD, (Entity) (Object) this);
    }

    @Inject(method = "startRiding(Lnet/minecraft/world/entity/Entity;ZZ)Z", at = @At("HEAD"))
    private void rustcore$ride(Entity vehicle, boolean force, boolean notify, CallbackInfoReturnable<Boolean> cir) {
        Phase.change(Why.RIDE, (Entity) (Object) this);
        Phase.change(Why.RIDE, vehicle);
    }


    /** Guard the command path before it builds a transition. */
    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDLjava/util/Set;FFZ)Z", at = @At("HEAD"))
    private void rustcore$teleport(CallbackInfoReturnable<Boolean> cir) {
        Phase.holdAll(Why.DIMENSION);
    }

    /**
     * 1.21: the portal destination is computed before teleport (Entity.handlePortal). The Nether portal searches and builds a portal
     * in the other level, the End portal places the obsidian platform there, the End gateway generates chunks and builds a gateway far
     * away; all of it touches another level or region. The hold therefore comes before
     * that search, and covers the teleport right after it.
     */
    @Inject(method = "handlePortal", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/PortalProcessor;getPortalDestination(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/world/level/portal/TeleportTransition;"))
    private void rustcore$portal(CallbackInfo ci) {
        Phase.holdAll(Why.DIMENSION);
    }
}
