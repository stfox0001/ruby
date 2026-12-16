package rustcore.mixin.free.forge;

import java.util.ArrayList;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.Snapshots;

/**
 * R8: NeoForge CommonHooks.onPlaceItemIntoWorld (Forge 1.20.1: ForgeHooks; same field accesses) captures, fires the place events for and restores only the changes of its own region thread
 * (rustcore.free.Snapshots), as the one Server thread does in the original; other threads use the level's fields.
 */
@Mixin(value = CommonHooks.class, remap = false)
abstract class SnapHooksMixin {
    @Redirect(method = "onPlaceItemIntoWorld",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/Level;captureBlockSnapshots:Z", opcode = Opcodes.PUTFIELD), require = 2)
    private static void rustcore$setCapture(Level level, boolean value) {
        Snapshots s = Snapshots.of(level);
        if (s != null) s.capture = value;
        else level.captureBlockSnapshots = value;
    }

    @SuppressWarnings("unchecked")
    @Redirect(method = "onPlaceItemIntoWorld",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/Level;capturedBlockSnapshots:Ljava/util/ArrayList;", opcode = Opcodes.GETFIELD), require = 3)
    private static ArrayList<BlockSnapshot> rustcore$captured(Level level) {
        Snapshots s = Snapshots.of(level);
        return s != null ? (ArrayList<BlockSnapshot>) (ArrayList<?>) s.captured : level.capturedBlockSnapshots;
    }

    @Redirect(method = "onPlaceItemIntoWorld",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/Level;restoringBlockSnapshots:Z", opcode = Opcodes.PUTFIELD), require = 2)
    private static void rustcore$setRestoring(Level level, boolean value) {
        Snapshots s = Snapshots.of(level);
        if (s != null) s.restoring = value;
        else level.restoringBlockSnapshots = value;
    }
}
