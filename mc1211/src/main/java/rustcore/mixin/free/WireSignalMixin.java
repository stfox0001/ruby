package rustcore.mixin.free;

import net.minecraft.world.level.block.RedStoneWireBlock;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.RegionThread;

/**
 * RedStoneWireBlock.shouldSignal is one field shared by the whole game. Regions tick at the same time, so each pool thread keeps its
 * own flag; otherwise one thread's value would leak into another's redstone. Every other thread keeps the field.
 */
@Mixin(RedStoneWireBlock.class)
abstract class WireSignalMixin {
    @Shadow
    private boolean shouldSignal;

    @Redirect(method = {"getSignal", "getDirectSignal", "isSignalSource"},
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/block/RedStoneWireBlock;shouldSignal:Z", opcode = Opcodes.GETFIELD), require = 3)
    private boolean rustcore$readSignal(RedStoneWireBlock self) {
        return Thread.currentThread() instanceof RegionThread t ? t.wireSignal : shouldSignal;
    }

    @Redirect(method = "getBlockSignal",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/block/RedStoneWireBlock;shouldSignal:Z", opcode = Opcodes.PUTFIELD), require = 2)
    private void rustcore$writeSignal(RedStoneWireBlock self, boolean value) {
        if (Thread.currentThread() instanceof RegionThread t) t.wireSignal = value;
        else shouldSignal = value;
    }
}
