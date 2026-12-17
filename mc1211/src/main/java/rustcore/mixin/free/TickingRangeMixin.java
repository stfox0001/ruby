package rustcore.mixin.free;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;
import rustcore.free.TickingRangeSnap;

/**
 * Part 1e: region threads call inBlockTickingRange (via Level.shouldTickBlocksAt in RegionTick.blockEntities)
 * and inEntityTickingRange (via ServerLevel.isPositionTickingWithEntitiesLoaded) while the Server thread's
 * chunk part mutates DistanceManager (and C2ME's NoOPTickingMap, which reads an unsynchronized
 * Long2ObjectLinkedOpenHashMap). Region threads read the window's lock-free snapshot instead.
 */
@Mixin(DistanceManager.class)
abstract class TickingRangeMixin implements TickingRangeSnap {
    @Unique
    private volatile Long2ByteOpenHashMap rustcore$tickingSnap;

    @Override
    public void rustcore$setTickingSnap(Long2ByteOpenHashMap snap) {
        rustcore$tickingSnap = snap;
    }

    @Unique private volatile it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<net.minecraft.util.TriState> rustcore$nearby;

    @Override
    public void rustcore$setNearbySnap(it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<net.minecraft.util.TriState> snap) {
        rustcore$nearby = snap;
    }

    // Fire, lava and per-player caps must not run updates on the server's live distance graph.
    @Inject(method = "hasPlayersNearby", at = @At("HEAD"), cancellable = true)
    private void rustcore$nearbySnap(long chunk, CallbackInfoReturnable<net.minecraft.util.TriState> cir) {
        if (!Threads.onRegionThread()) return;
        var view = rustcore$nearby;
        if (view != null) cir.setReturnValue(view.get(chunk));
    }

    @Inject(method = "inBlockTickingRange", at = @At("HEAD"), cancellable = true)
    private void rustcore$inBlockTickingRange(long chunkPos, CallbackInfoReturnable<Boolean> cir) {
        if (!Threads.onRegionThread()) return;
        Long2ByteOpenHashMap snap = rustcore$tickingSnap;
        if (snap != null) cir.setReturnValue((snap.get(chunkPos) & BLOCK_TICKING) != 0);
    }

    @Inject(method = "inEntityTickingRange", at = @At("HEAD"), cancellable = true)
    private void rustcore$inEntityTickingRange(long chunkPos, CallbackInfoReturnable<Boolean> cir) {
        if (!Threads.onRegionThread()) return;
        Long2ByteOpenHashMap snap = rustcore$tickingSnap;
        if (snap != null) cir.setReturnValue((snap.get(chunkPos) & ENTITY_TICKING) != 0);
    }
}
