package rustcore.mixin.free.forge;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.Snapshots;

/** R8: drops are held back only while this region thread restores snapshots (rustcore.free.Snapshots); other threads use the level's field. */
@Mixin(Block.class)
abstract class SnapBlockMixin {
    @Redirect(method = "popResource(Lnet/minecraft/world/level/Level;Ljava/util/function/Supplier;Lnet/minecraft/world/item/ItemStack;)V",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/Level;restoringBlockSnapshots:Z", opcode = Opcodes.GETFIELD, remap = false), require = 1)
    private static boolean rustcore$restoring(Level level) {
        Snapshots s = Snapshots.of(level);
        return s != null ? s.restoring : level.restoringBlockSnapshots;
    }

    /** The original reads the field through ServerLevel here. */
    @Redirect(method = "popExperience",
        at = @At(value = "FIELD", target = "Lnet/minecraft/server/level/ServerLevel;restoringBlockSnapshots:Z", opcode = Opcodes.GETFIELD, remap = false), require = 1)
    private boolean rustcore$restoringXp(ServerLevel level) {
        Snapshots s = Snapshots.of(level);
        return s != null ? s.restoring : level.restoringBlockSnapshots;
    }
}
