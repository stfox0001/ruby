package rustcore.mixin.free.forge;

import java.util.ArrayList;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.Snapshots;

/** R8: Level.setBlock captures into the snapshot state of this region thread (rustcore.free.Snapshots); other threads use the level's fields. */
@Mixin(Level.class)
abstract class SnapLevelMixin {
    @Redirect(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/Level;captureBlockSnapshots:Z", opcode = Opcodes.GETFIELD, remap = false), require = 1)
    private boolean rustcore$capture(Level self) {
        Snapshots s = Snapshots.of(self);
        return s != null ? s.capture : self.captureBlockSnapshots;
    }

    @SuppressWarnings("unchecked")
    @Redirect(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/Level;capturedBlockSnapshots:Ljava/util/ArrayList;", opcode = Opcodes.GETFIELD, remap = false), require = 2)
    private ArrayList<BlockSnapshot> rustcore$captured(Level self) {
        Snapshots s = Snapshots.of(self);
        return s != null ? (ArrayList<BlockSnapshot>) (ArrayList<?>) s.captured : self.capturedBlockSnapshots;
    }
}
