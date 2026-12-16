package rustcore.mixin.forge;

import java.util.List;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.Block;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.loader.forge.CapturedDrops;

/**
 * NeoForge 1.21.1 only (new since Forge 1.20.1): Block.dropResources captures the drops of popResource in the static field capturedDrops
 * (beginCapturingDrops / stopCapturingDrops) and hands them to CommonHooks.handleBlockDrops. With regions on several threads one thread
 * would take or lose the drops of another, so every read and write of the field goes to a per-thread list (rustcore.loader.forge.CapturedDrops).
 * Applied in every mode: on one thread nothing changes.
 */
@Mixin(Block.class)
abstract class CapturedDropsMixin {
    /** stopCapturingDrops reads it once, popResource(Level, Supplier, ItemStack) twice (the test and the add). */
    @Redirect(method = {"stopCapturingDrops", "popResource(Lnet/minecraft/world/level/Level;Ljava/util/function/Supplier;Lnet/minecraft/world/item/ItemStack;)V"},
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/block/Block;capturedDrops:Ljava/util/List;", opcode = Opcodes.GETSTATIC), require = 3)
    private static List<ItemEntity> rustcore$getDrops() {
        return CapturedDrops.get();
    }

    /** beginCapturingDrops sets a new list, stopCapturingDrops null. */
    @Redirect(method = {"beginCapturingDrops", "stopCapturingDrops"},
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/block/Block;capturedDrops:Ljava/util/List;", opcode = Opcodes.PUTSTATIC), require = 2)
    private static void rustcore$setDrops(List<ItemEntity> drops) {
        CapturedDrops.set(drops);
    }
}
