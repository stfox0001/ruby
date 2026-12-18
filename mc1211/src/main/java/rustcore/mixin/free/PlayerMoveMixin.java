package rustcore.mixin.free;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.injection.At;
import rustcore.free.Threads;
import rustcore.free.TrackerNear;

/**
 * ChunkMap.move on a region thread (a spectator's camera, every tick) walks a copy of the tracked entities taken under the
 * lock of the synchronized entityMap (SafeMaps), so another region adding a tracked entity meanwhile cannot break the walk. R11S: the
 * walk keeps only the entries of regions this thread holds; the others see the player in the window (Threads.trackedHere).
 * The fully held Server-thread window may narrow the unmodified values view to ordered candidates.
 */
@Mixin(value = ChunkMap.class, priority = 1500)
abstract class PlayerMoveMixin {
    @WrapOperation(method = "move(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<?> rustcore$tracked(Int2ObjectMap<?> map, Operation<ObjectCollection<?>> original, ServerPlayer player) {
        if (!Threads.onRegionThread()) {
            ObjectCollection<?> values = original.call(map);
            // Let another WrapOperation/Redirect keep its own iterable, order and side effects.
            // Only narrow the values view of Ruby's authoritative synchronous map.
            ObjectCollection<?> near = TrackerNear.select(map, values, (ChunkMapAccess) (Object) this, player);
            return near == null ? values : near;
        }
        ObjectArrayList<Object> copy;
        synchronized (map) {
            copy = new ObjectArrayList<>(original.call(map));
        }
        return Threads.trackedHere(player, copy);
    }
}
