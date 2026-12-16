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

/**
 * Part 1e: ChunkMap.move on a region thread (a spectator's camera, every tick) walks a copy of the tracked entities taken under the
 * lock of the synchronized entityMap (SafeMaps), so another region adding a tracked entity meanwhile cannot break the walk. R11S: the
 * walk keeps only the entries of regions this thread holds; the others see the player in the window (Threads.trackedHere).
 */
// T6: priority above the default 1000, so this redirect also applies to Krypton's @Overwrite of ChunkMap.move (flushconsolidation),
// whose body walks entityMap.values() the same way. A WrapOperation, not a Redirect, so another mod's redirect of this call composes
// instead of failing the start (two redirects of one call are a critical injection failure). VMP's redirect here
// (optimize_nearby_entity_tracking_lookups, priority 1050) is turned off from fabric.mod.json (vmp:incompatibleConfig): its tracker
// replaces ChunkMap.tick(), which regions cut themselves (RegionTracker), and its maps are not safe from region threads. With
// -Dvmp.ignoreIncompatibleConfig=true VMP's redirect returns an empty collection here, so the copy below is empty.
@Mixin(value = ChunkMap.class, priority = 1500)
abstract class PlayerMoveMixin {
    @WrapOperation(method = "move(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<?> rustcore$tracked(Int2ObjectMap<?> map, Operation<ObjectCollection<?>> original, ServerPlayer player) {
        if (!Threads.onRegionThread()) return original.call(map);
        ObjectArrayList<Object> copy;
        synchronized (map) {
            copy = new ObjectArrayList<>(original.call(map));
        }
        return Threads.trackedHere(player, copy);
    }
}
