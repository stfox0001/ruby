package rustcore.mixin.free.forge;

import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.Snapshots;

/** R8: LevelChunk.setBlockState skips onPlace only while this region thread captures (rustcore.free.Snapshots); other threads use the level's field. */
@Mixin(LevelChunk.class)
abstract class SnapChunkMixin {
    @Redirect(method = "setBlockState",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/Level;captureBlockSnapshots:Z", opcode = Opcodes.GETFIELD, remap = false), require = 1)
    private boolean rustcore$capture(Level level) {
        Snapshots s = Snapshots.of(level);
        return s != null ? s.capture : level.captureBlockSnapshots;
    }
}
