package rustcore.mixin.free;

import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.FreeLevel;

/** Land follows the chunks: a chunk counts from setLoaded(true) (before its block entities and ticks are registered). */
@Mixin(LevelChunk.class)
abstract class LevelChunkMixin {
    @Inject(method = "setLoaded", at = @At("HEAD"))
    private void rustcore$loaded(boolean loaded, CallbackInfo ci) {
        FreeLevel fl = FreeLevel.of(((LevelChunk) (Object) this).getLevel());
        if (fl == null) return;
        if (loaded) fl.chunkLoaded((LevelChunk) (Object) this);
        else fl.falseLoads++;
    }

    /** Part 1e (plan section 10): a region thread changing a chunk of another region enters that region first. */
    @Inject(method = {"setBlockEntity", "removeBlockEntity"}, at = @At("HEAD"))
    private void rustcore$foreign(CallbackInfo ci) {
        rustcore$touch();
    }

    @Inject(method = "setBlockState", at = @At("HEAD"))
    private void rustcore$foreignState(net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState state, boolean moved, org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<net.minecraft.world.level.block.state.BlockState> cir) {
        rustcore$touch();
    }

    @org.spongepowered.asm.mixin.Shadow
    private boolean loaded;

    @org.spongepowered.asm.mixin.Unique
    private void rustcore$touch() {
        if (!rustcore.free.Threads.onRegionThread()) {
            if (!this.loaded) return; // still being built or promoted (its block entities are copied in): no other thread can see it yet
            // safety net: the Server thread writing a chunk of a region it does not hold while regions run is counted ("server foreign
            // writes") and its stack logged once per call site (rustcore.free.Global.checkServerWrite); nothing else changes.
            LevelChunk self = (LevelChunk) (Object) this;
            net.minecraft.world.level.ChunkPos p = self.getPos();
            rustcore.free.Global.checkServerWrite(self.getLevel(), p.getMinBlockX(), p.getMinBlockZ(), "LevelChunk.setBlockState/BlockEntity");
            return;
        }
        LevelChunk self = (LevelChunk) (Object) this;
        net.minecraft.world.level.ChunkPos p = self.getPos();
        rustcore.free.Threads.touch(self.getLevel(), p.getMinBlockX(), p.getMinBlockZ());
    }
}
