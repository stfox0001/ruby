package rustcore.mixin;

import net.minecraft.server.level.ColumnPos;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.RustDensity;
import rustcore.Terrain;

/** A chunk copies all formulas of its dimension. This gives it those that Rust calculates, which have almost no parts. */
@Mixin(NoiseChunk.class)
abstract class NoiseChunkMixin implements Terrain.Timed {
    @Shadow @Final int noiseSizeXZ;
    @Shadow @Final int firstNoiseX;
    @Shadow @Final int firstNoiseZ;
    @Shadow @Final private Blender blender;
    @Shadow @Final NoiseSettings noiseSettings;
    @Shadow @Final int cellHeight;
    @Shadow @Final private DensityFunction initialDensityNoJaggedness;

    @Unique
    private NoiseRouter rustcore$original, rustcore$used;
    @Unique
    private long rustcore$nanos;

    @Override
    public NoiseRouter rustcore$original() {
        return rustcore$original;
    }

    @Override
    public NoiseRouter rustcore$used() {
        return rustcore$used;
    }

    @Override
    public long rustcore$add(long nanos) {
        return rustcore$nanos += nanos;
    }

    /**
     * The one call of router() in the constructor. Not a @ModifyVariable on the STORE: the production game classes have no local variable
     * table, so Mixin rebuilds it with an analyzer, and that failed in a pack (AnalyzerException at instruction 220).
     */
    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/RandomState;router()Lnet/minecraft/world/level/levelgen/NoiseRouter;"))
    private NoiseRouter rustcore$formulas(RandomState random) {
        NoiseRouter router = random.router();
        rustcore$original = router;
        return rustcore$used = Terrain.choose(router, blender, noiseSizeXZ == 4);
    }

    @ModifyVariable(method = "cachedClimateSampler", at = @At("HEAD"), argsOnly = true)
    private NoiseRouter rustcore$climate(NoiseRouter router) {
        return router == rustcore$original ? rustcore$used : router;
    }

    /** Starts the search of the original where it will end, so that code of other mods in it still runs. */
    @ModifyVariable(method = "computePreliminarySurfaceLevel", at = @At(value = "STORE", ordinal = 0), ordinal = 3)
    private int rustcore$surface(int top, long column) {
        if (!(initialDensityNoJaggedness instanceof RustDensity r) || !r.quick()) return top;
        int bottom = noiseSettings.minY(), y = r.highest(ColumnPos.getX(column), ColumnPos.getZ(column), top, bottom, cellHeight, 0.390625);
        if (y == Integer.MIN_VALUE) return top; // Rust error: the original searches the whole column itself
        return y == Integer.MAX_VALUE ? bottom - 1 : y;
    }

    @Inject(method = "stopInterpolation", at = @At("RETURN"))
    private void rustcore$finished(CallbackInfo ci) {
        // Others are single columns, for the heights of structures.
        if (noiseSizeXZ == 4) Terrain.finished(rustcore$used);
    }

    @Inject(method = "computePreliminarySurfaceLevel", at = @At("RETURN"))
    private void rustcore$checkSurface(long column, CallbackInfoReturnable<Integer> cir) {
        if (!(initialDensityNoJaggedness instanceof RustDensity r) || r.quick()) return;
        int bottom = noiseSettings.minY(), x = ColumnPos.getX(column), z = ColumnPos.getZ(column);
        int y = r.highest(x, z, bottom + noiseSettings.height(), bottom, cellHeight, 0.390625);
        if (y != Integer.MIN_VALUE) r.compare(y, cir.getReturnValue(), x, z); // after a Rust error only the original counts
    }

    @Inject(method = "wrapNew", at = @At("HEAD"), cancellable = true)
    private void rustcore$place(DensityFunction f, CallbackInfoReturnable<DensityFunction> cir) {
        if (f instanceof RustDensity r) cir.setReturnValue(r.in(firstNoiseX, firstNoiseZ, noiseSizeXZ));
    }
}
