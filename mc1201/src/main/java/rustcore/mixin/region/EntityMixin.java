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

    @Inject(method = "startRiding(Lnet/minecraft/world/entity/Entity;Z)Z", at = @At("HEAD"))
    private void rustcore$ride(Entity vehicle, boolean force, CallbackInfoReturnable<Boolean> cir) {
        Phase.change(Why.RIDE, (Entity) (Object) this);
        Phase.change(Why.RIDE, vehicle);
    }


    @Inject(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDLjava/util/Set;FF)Z", at = @At("HEAD"))
    private void rustcore$teleport(CallbackInfoReturnable<Boolean> cir) {
        Phase.holdAll(Why.DIMENSION);
    }
}
