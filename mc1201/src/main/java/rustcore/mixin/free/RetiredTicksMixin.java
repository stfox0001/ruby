package rustcore.mixin.free;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The late install of free regions (rustcore.free.LateStart) moves every chunk container out of a level's original blockTicks and
 * fluidTicks into the level's RegionTicks. A mod that kept the original object would schedule into a LevelTicks without containers, which
 * the original drops silently; once retired, the original forwards its calls to the RegionTicks that took its place. Every other
 * LevelTicks (those of the regions, of mods, of levels without free regions) has no target and runs its own code.
 */
@Mixin(LevelTicks.class)
abstract class RetiredTicksMixin<T> implements rustcore.free.RetiredTicks {
    @Unique
    private LevelTicks<T> rustcore$movedTo;

    @Override
    @SuppressWarnings("unchecked")
    public void rustcore$retireTo(LevelTicks<?> to) {
        rustcore$movedTo = (LevelTicks<T>) to;
    }

    @Inject(method = "schedule", at = @At("HEAD"), cancellable = true)
    private void rustcore$schedule(ScheduledTick<T> tick, CallbackInfo ci) {
        LevelTicks<T> to = rustcore$movedTo;
        if (to == null) return;
        to.schedule(tick);
        ci.cancel();
    }

    @Inject(method = "hasScheduledTick", at = @At("HEAD"), cancellable = true)
    private void rustcore$has(BlockPos pos, T type, CallbackInfoReturnable<Boolean> cir) {
        LevelTicks<T> to = rustcore$movedTo;
        if (to != null) cir.setReturnValue(to.hasScheduledTick(pos, type));
    }

    @Inject(method = "willTickThisTick", at = @At("HEAD"), cancellable = true)
    private void rustcore$will(BlockPos pos, T type, CallbackInfoReturnable<Boolean> cir) {
        LevelTicks<T> to = rustcore$movedTo;
        if (to != null) cir.setReturnValue(to.willTickThisTick(pos, type));
    }

    @Inject(method = "clearArea", at = @At("HEAD"), cancellable = true)
    private void rustcore$clear(BoundingBox box, CallbackInfo ci) {
        LevelTicks<T> to = rustcore$movedTo;
        if (to == null) return;
        to.clearArea(box);
        ci.cancel();
    }

    @Inject(method = "count", at = @At("HEAD"), cancellable = true)
    private void rustcore$count(CallbackInfoReturnable<Integer> cir) {
        LevelTicks<T> to = rustcore$movedTo;
        if (to != null) cir.setReturnValue(to.count());
    }
}
