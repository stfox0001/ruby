package rustcore.mixin.free;

import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.FreeEntity;
import rustcore.free.FreeLevel;
import rustcore.free.RegionData;

@Mixin(Entity.class)
abstract class EntityMixin implements FreeEntity {
    @Unique
    private RegionData rustcore$zone;
    @Unique
    private int rustcore$looped = Integer.MIN_VALUE;
    @Unique
    private int rustcore$ticked = Integer.MIN_VALUE;
    /** The id of the vehicle at that tick, -1 for none: a mount or dismount between two ticks of one tick is the original's (FreeLevel.remounts). */
    @Unique
    private int rustcore$tickedVehicle = -1;

    @Override
    public RegionData rustcore$zone() {
        return rustcore$zone;
    }

    @Override
    public void rustcore$zone(RegionData zone) {
        rustcore$zone = zone;
    }

    @Override
    public int rustcore$looped() {
        return rustcore$looped;
    }

    @Override
    public void rustcore$looped(int tick) {
        rustcore$looped = tick;
    }

    /**
     * Audit: no entity is ticked twice in one server tick, unless it got on or off a vehicle between the two ticks, which the original
     * does too (FreeLevel.remounts). Counted only once free regions run: before the late install the levels tick as
     * the original and FreeLevel.tickNow does not move, so every entity tick there would count.
     */
    @Inject(method = "tick", at = @At("HEAD"))
    private void rustcore$countTick(CallbackInfo ci) {
        int now = FreeLevel.tickId();
        Entity vehicle = ((Entity) (Object) this).getVehicle();
        int v = vehicle == null ? -1 : vehicle.getId();
        if (rustcore$ticked == now && rustcore.free.Global.active()) FreeLevel.doubleTick((Entity) (Object) this, v != rustcore$tickedVehicle);
        rustcore$ticked = now;
        rustcore$tickedVehicle = v;
    }

    /**
     * Part 1e: an entity moved by a region thread first enters the region that owns it (its section and fields are that region's), then
     * the region at the new position.
     */
    @Inject(method = "setPosRaw", at = @At("HEAD"))
    private void rustcore$move(double x, double y, double z, CallbackInfo ci) {
        if (rustcore$zone == null) return;
        if (rustcore.free.Global.THREADS && rustcore.free.Lockstep.on()) {
            Entity self = (Entity) (Object) this;
            if ((self.getBlockX() >> 6) != (net.minecraft.util.Mth.floor(x) >> 6)
                || (self.getBlockZ() >> 6) != (net.minecraft.util.Mth.floor(z) >> 6)) FreeLevel.movedSection(self);
        }
        if (!rustcore.free.Threads.onRegionThread()) return;
        rustcore.free.Threads.touchOwnerMove(this);
        rustcore.free.Threads.touch(((Entity) (Object) this).level(), net.minecraft.util.Mth.floor(x), net.minecraft.util.Mth.floor(z));
    }

    /**
     * Part 1e: a dismount on a region thread (stopRiding, ServerPlayer.dismountTo of a pearl, ejectPassengers) changes the rider's vehicle
     * field and the vehicle's passenger list before any setPos, so it first enters the regions that own the rider and the vehicle.
     */
    @Inject(method = "removeVehicle", at = @At("HEAD"))
    private void rustcore$dismount(CallbackInfo ci) {
        if (!rustcore.free.Threads.onRegionThread()) return;
        // The rider's owner first: the vehicle field belongs to it, so it is read only once that region is held.
        rustcore.free.Threads.touchOwner(this);
        Entity vehicle = ((Entity) (Object) this).getVehicle();
        if (vehicle != null) rustcore.free.Threads.touchOwner((FreeEntity) vehicle);
    }
}
