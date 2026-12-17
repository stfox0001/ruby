package rustcore.mixin.ordered;

import net.minecraft.util.profiling.Profiler;

import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.ordered.Audit;
import rustcore.ordered.Colliders;
import rustcore.ordered.Kind;
import rustcore.ordered.Ordered;
import rustcore.ordered.PayModel;
import net.minecraft.util.profiling.InactiveProfiler;

/**
 * C2: getEntityCollisions in Entity.collide (plan 5.1). Only with kind COLLIDERS (OrderedPlugin). Owner: part A.
 * A skip returns List.of(), what vanilla returns when nothing matches, after the same profiler count. A compared skip (audit, or
 * 1 in 256 in on) runs the original and returns its result.
 */
@Mixin(Entity.class)
public abstract class EntityCollidersMixin {
    @Redirect(method = "collide", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getEntityCollisions(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;"))
    private List<VoxelShape> rustcore$colliders(Level level, Entity self, AABB box) {
        if (!Ordered.kindOn(Kind.COLLIDERS)) return level.getEntityCollisions(self, box);
        // One in 64 uses is timed for the pay model (the check, and on a skip the original too), so the kind is judged on its gain.
        // The count is the owner's PayModel's (one thread), not a static that every region thread would write.
        PayModel pay = Ordered.pay();
        int use = pay == null ? 1 : pay.use(Kind.COLLIDERS);
        boolean sample = pay != null && (use & 63) == 0 && Profiler.get() == InactiveProfiler.INSTANCE;
        long t0 = sample ? System.nanoTime() : 0;
        boolean none = Colliders.noneNear(level, self, box);
        if (!none) {
            if (pay != null) {
                pay.miss(Kind.COLLIDERS, PayModel.MISS_OTHER, -1);
                if (sample) pay.spent(Kind.COLLIDERS, (System.nanoTime() - t0) * 64);
            }
            return level.getEntityCollisions(self, box);
        }
        if (pay != null) {
            if (sample) {
                // The original's result is dropped (it is empty when the check is right; the audit compares it). No profiler runs.
                long t1 = System.nanoTime();
                level.getEntityCollisions(self, box);
                pay.hit(Kind.COLLIDERS, (t1 - t0) * 64);
                pay.vanilla(Kind.COLLIDERS, System.nanoTime() - t1);
            } else {
                pay.hit(Kind.COLLIDERS, 0);
            }
        }
        if (Audit.compare(use)) {
            Audit.collidersCompared();
            List<VoxelShape> real = level.getEntityCollisions(self, box);
            if (!real.isEmpty()) Audit.collidersWrong(self.getClass().getName() + " at " + self.position() + " box " + box + ": " + real.size() + " shapes");
            return real;
        }
        Profiler.get().incrementCounter("getEntities");
        return List.of();
    }
}
