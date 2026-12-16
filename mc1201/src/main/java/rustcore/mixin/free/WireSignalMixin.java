package rustcore.mixin.free;

import net.minecraft.world.level.block.RedStoneWireBlock;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.RegionThread;

/**
 * R1: RedStoneWireBlock.shouldSignal is one field on the one dust block of the game. calculateTargetStrength sets it false around
 * getBestNeighborSignal so that dust does not count other dust as a source; getSignal, getDirectSignal and isSignalSource read it.
 * Pool threads tick regions at the same time, so one thread's "false" made another thread's dust and pistons see 0, or its "true"
 * let another thread's dust power itself (a repeater clock saturated and stopped). Each pool thread keeps its own flag; every other
 * thread keeps the field, as in the original (this mixin exists only with -Druby.regions=free).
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

    @Redirect(method = "calculateTargetStrength",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/block/RedStoneWireBlock;shouldSignal:Z", opcode = Opcodes.PUTFIELD), require = 2)
    private void rustcore$writeSignal(RedStoneWireBlock self, boolean value) {
        if (Thread.currentThread() instanceof RegionThread t) t.wireSignal = value;
        else shouldSignal = value;
    }
}
