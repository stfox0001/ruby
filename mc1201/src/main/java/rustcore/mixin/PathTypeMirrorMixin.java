package rustcore.mixin;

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

/**
 * 1.20.6: keeps the copy of the level's PathTypeCache that the Rust path search checks its reads against (rustcore.PathTypeMirror). Changes
 * nothing of the cache itself. With free regions free.PathTypeCacheMixin replaces getOrCompute and invalidate and keeps the copy itself,
 * under the cache's lock.
 */
@Mixin(PathTypeCache.class)
abstract class PathTypeMirrorMixin implements PathTypeMirror.Holder {
    @Shadow
    @Final
    private long[] positions;
    @Shadow
    @Final
    private PathType[] pathTypes;

    @Unique
    private final long rustcore$mirror = PathTypeMirror.allocate(this);

    @Override
    public long rustcore$mirror() {
        return rustcore$mirror;
    }

    @Override
    public PathType rustcore$peek(long pos) {
        int i = PathTypeMirror.slot(pos);
        if (rustcore.free.Free.ON || rustcore.region.Hooks.INSTALLED) {
            synchronized (this) {
                return positions[i] == pos ? pathTypes[i] : null;
            }
        }
        return positions[i] == pos ? pathTypes[i] : null;
    }

    @Inject(method = "compute", at = @At("RETURN"))
    private void rustcore$computed(BlockGetter level, BlockPos pos, int i, long l, CallbackInfoReturnable<PathType> cir) {
        PathTypeMirror.put(rustcore$mirror, i, l, cir.getReturnValue());
    }

    @Inject(method = "invalidate", at = @At("HEAD"))
    private void rustcore$invalidate(BlockPos pos, CallbackInfo ci) {
        if (rustcore.free.Free.ON || rustcore.region.Hooks.INSTALLED) return;
        long l = pos.asLong();
        int i = PathTypeMirror.slot(l);
        if (positions[i] == l) PathTypeMirror.clear(rustcore$mirror, i);
    }
}
