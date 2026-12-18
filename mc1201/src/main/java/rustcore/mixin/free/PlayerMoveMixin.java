package rustcore.mixin.free;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.Threads;
import rustcore.free.TrackerNear;

/**
 * ChunkMap.move on a region thread (a spectator's camera, every tick) walks a copy of the tracked entities taken under the
 * lock of the synchronized entityMap (SafeMaps), so another region adding a tracked entity meanwhile cannot break the walk. R11S: the
 * walk keeps only the entries of regions this thread holds; the others see the player in the window (Threads.trackedHere).
 * In the fully held Server-thread window the same loop can use the ordered spatial candidates instead.
 */
// priority above the default 1000, so this redirect also applies to Krypton's @Overwrite of ChunkMap.move (flushconsolidation),
// whose body walks entityMap.values() the same way.
@Mixin(value = ChunkMap.class, priority = 1500)
abstract class PlayerMoveMixin {
    @Redirect(method = "move(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<?> rustcore$tracked(Int2ObjectMap<?> map, ServerPlayer player) {
        if (!Threads.onRegionThread()) {
            ObjectCollection<?> near = TrackerNear.select(map, (ChunkMapAccess) (Object) this, player);
            return near == null ? map.values() : near;
        }
        ObjectArrayList<Object> copy;
        synchronized (map) {
            copy = new ObjectArrayList<>(map.values());
        }
        return Threads.trackedHere(player, copy);
    }
}
