package rustcore.mixin.free;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.Threads;

/**
 * Part 1e: ChunkMap.playerLoadedChunk walks entityMap.values() to show the entities of a chunk a player just got. In free mode it runs
 * outside the window: on the Server thread in Global.serve (a chunk task: the chunk send of prepareTickingChunk, or C2ME's
 * onMakeChunkAccessible) and on a region thread (ChunkMap.move to updateChunkTracking), while region threads add and remove tracked
 * entities. The walk of the synchronized entityMap (SafeMaps) without its lock then broke: NullPointerException "this.wrapped is null"
 * in Int2ObjectOpenHashMap$MapIterator.nextEntry (seen in DeceasedCraft). So it walks a copy taken under the
 * lock, in the map's own order; on a region thread only the entries of regions it holds, as ChunkMap.move does (Threads.trackedHere).
 * The map is the plain one when free regions are not installed: then the original walk, unchanged.
 */
@Mixin(value = ChunkMap.class, priority = 1500)
abstract class PlayerLoadedChunkMixin {
    @Redirect(method = "playerLoadedChunk", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<?> rustcore$trackedForChunk(Int2ObjectMap<?> map, ServerPlayer player, MutableObject<ClientboundLevelChunkWithLightPacket> packet, LevelChunk chunk) {
        if (!(map instanceof Int2ObjectMaps.SynchronizedMap<?>)) return map.values();
        ObjectArrayList<Object> copy;
        synchronized (map) {
            copy = new ObjectArrayList<>(map.values());
        }
        return Threads.onRegionThread() ? Threads.trackedHere(player, copy) : copy;
    }
}
