package rustcore.mixin.free;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.Global;
import rustcore.free.Threads;

/** Shares fluid shapes by identity; final FluidState retains identity equals and hashCode.
 * Compute misses before publishing with putIfAbsent: a block read may wait for a chunk, so it must not hold a map bin or LEAF lock. Guard
 * foreign maps with LEAF and leave the pre-start path unchanged. */
@Mixin(FlowingFluid.class)
abstract class FluidShapeMixin implements rustcore.free.SafeShapes {
    @Shadow
    @Final
    @Mutable
    private Map<FluidState, VoxelShape> shapes;

    /** Server thread, when the region threads start; only the original map is swapped. */
    @Override
    public void rustcore$makeSafe() {
        Map<FluidState, VoxelShape> now = shapes;
        if (now.getClass() == java.util.IdentityHashMap.class) shapes = new ConcurrentHashMap<>(now);
    }

    @Redirect(method = "getShape", at = @At(value = "INVOKE", target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;"))
    private Object rustcore$freeShape(Map<Object, Object> shapes, Object state, Function<Object, Object> make) {
        if (shapes instanceof ConcurrentHashMap) {
            Object shape = shapes.get(state);
            if (shape != null) return shape;
            Object made = make.apply(state);
            if (made == null) return null;
            shape = shapes.putIfAbsent(state, made);
            return shape != null ? shape : made;
        }
        if (!Global.threadsOn()) return shapes.computeIfAbsent(state, make);
        Object shape;
        Threads.leafLock();
        try {
            shape = shapes.get(state);
        } finally {
            Threads.leafUnlock();
        }
        if (shape != null) return shape;
        Object made = make.apply(state);
        if (made == null) return null;
        Threads.leafLock();
        try {
            shape = shapes.putIfAbsent(state, made);
        } finally {
            Threads.leafUnlock();
        }
        return shape != null ? shape : made;
    }
}
