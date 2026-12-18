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
 * Copies ChunkMap.entityMap under its lock on region threads and keeps only entries owned by held
 * regions so concurrent tracker updates cannot break ChunkMap.move. Uses priority 1500 and
 * WrapOperation so it composes with Krypton's @Overwrite and other mods' redirects.
 */
@Mixin(value = ChunkMap.class, priority = 1500)
abstract class PlayerMoveMixin {
    @WrapOperation(method = "move(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<?> rustcore$tracked(Int2ObjectMap<?> map, Operation<ObjectCollection<?>> original, ServerPlayer player) {
        if (!Threads.onRegionThread()) {
            ObjectCollection<?> rows = original.call(map);
            ObjectCollection<?> near = TrackerNear.select(map, (ChunkMapAccess) (Object) this, player, rows);
            return near == null ? rows : near;
        }
        ObjectArrayList<Object> copy;
        synchronized (map) {
            copy = new ObjectArrayList<>(original.call(map));
        }
        return Threads.trackedHere(player, copy);
    }
}
