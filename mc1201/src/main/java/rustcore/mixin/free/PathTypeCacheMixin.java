package rustcore.mixin.free;

import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.PathTypeMirror;
import rustcore.mixin.WalkNodeEvaluatorAccess;

/**
 * 1.20.6: ServerLevel's PathTypeCache (one per level) keeps a position and its path type in two arrays. With free regions, mobs of several
 * regions search paths at once and block changes invalidate entries from several threads, so a reader could pair one position with
 * another position's type. Here a slot's pair is read and written under the cache's lock; the type itself is computed outside it, the
 * same way and from the same block as the original (WalkNodeEvaluator.getPathTypeFromState). Without free regions the original runs.
 * Also keeps the copy that the Rust path search reads (rustcore.PathTypeMirror, under the same lock; PathTypeMirrorMixin does it otherwise).
 */
@Mixin(PathTypeCache.class)
abstract class PathTypeCacheMixin {
    @Shadow
    @Final
    private long[] positions;
    @Shadow
    @Final
    private PathType[] pathTypes;
    @Unique private final long[] rustcore$epochs = new long[PathTypeMirror.SLOTS];

    @Inject(method = "getOrCompute", at = @At("HEAD"), cancellable = true, require = 1)
    private void rustcore$getOrCompute(BlockGetter level, BlockPos pos, CallbackInfoReturnable<PathType> cir) {
        if (!rustcore.free.Free.ON && !rustcore.region.Hooks.INSTALLED) return;
        long l = pos.asLong();
        int i = (int) HashCommon.mix(l) & 4095;
        long epoch;
        synchronized (this) {
            epoch = rustcore$epochs[i];
            PathType known = positions[i] == l ? pathTypes[i] : null;
            if (known != null) {
                cir.setReturnValue(known);
                return;
            }
        }
        PathType type = WalkNodeEvaluatorAccess.rustcore$fromState(level, pos);
        synchronized (this) {
            // A concurrent change can invalidate a miss before its computed value returns.
            if (rustcore$epochs[i] != epoch) {
                cir.setReturnValue(type);
                return;
            }
            rustcore$epochs[i]++;
            positions[i] = l;
            pathTypes[i] = type;
            if ((Object) this instanceof PathTypeMirror.Holder mirror) PathTypeMirror.put(mirror.rustcore$mirror(), i, l, type);
        }
        cir.setReturnValue(type);
    }

    @Inject(method = "invalidate", at = @At("HEAD"), cancellable = true, require = 1)
    private void rustcore$invalidate(BlockPos pos, CallbackInfo ci) {
        if (!rustcore.free.Free.ON && !rustcore.region.Hooks.INSTALLED) return;
        long l = pos.asLong();
        int i = (int) HashCommon.mix(l) & 4095;
        synchronized (this) {
            rustcore$epochs[i]++;
            if (positions[i] == l) {
                pathTypes[i] = null;
                if ((Object) this instanceof PathTypeMirror.Holder mirror) PathTypeMirror.clear(mirror.rustcore$mirror(), i);
            }
        }
        ci.cancel();
    }
}
