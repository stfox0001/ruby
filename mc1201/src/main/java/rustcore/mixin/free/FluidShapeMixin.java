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

/**
 * C7 (plan section 6, LEAF row "fluid shapes"): the shape cache of each FlowingFluid is a plain IdentityHashMap that every level and every
 * region thread fills. When the region threads start (rustcore.free.Global, the start of free regions) it is swapped for a ConcurrentHashMap
 * with the same content. That keeps the identity keys: FluidState
 * is final and neither it nor StateHolder overrides equals or hashCode (vanilla, Fabric and the Forge patches), so equals is ==.
 * A hit is a plain get, without a lock; ConcurrentHashMap orders the put of a shape before every get that sees it.
 *
 * <p>A miss computes the shape outside any lock, because it reads the block above (a chunk access may wait for the Server thread), and not
 * with ConcurrentHashMap.computeIfAbsent, which would hold a bin lock during that read (and throws on a nested fill of the same bin).
 * Then putIfAbsent: the first shape put in wins, as with computeIfAbsent in some serial order.
 *
 * <p>If another mod put its own map into the field, it is left there and its reads and writes take the LEAF lock as before. Until the
 * region threads start (and on a server where they never start, or in single player) the map stays the original IdentityHashMap and the
 * original call runs unchanged.
 */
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
