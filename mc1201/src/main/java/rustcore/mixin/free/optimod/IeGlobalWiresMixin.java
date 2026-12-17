package rustcore.mixin.free.optimod;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.mods.WireIndex;

/** Connectors by chunk, and only networks with work in each tick (WireIndex). */
@Pseudo
@Mixin(targets = "blusunrize.immersiveengineering.api.wires.GlobalWireNetwork", remap = false)
abstract class IeGlobalWiresMixin {
    @Shadow(remap = false) @Final @Mutable private Map<Object, Object> localNetsByPos;
    @Shadow(remap = false) @Final @Mutable private Set<Object> localNetSet;

    @Inject(method = "<init>", at = @At("TAIL"), remap = false)
    private void rustcore$index(CallbackInfo ci) {
        localNetsByPos = WireIndex.points(localNetsByPos);
        localNetSet = WireIndex.nets(localNetSet);
    }

    @Inject(method = "getAllConnectorsIn", at = @At("HEAD"), cancellable = true, remap = false)
    private void rustcore$inChunk(ChunkPos pos, CallbackInfoReturnable<Collection<?>> cir) {
        if (localNetsByPos instanceof WireIndex.Points p) cir.setReturnValue(p.in(pos));
    }

    @Redirect(method = "update", at = @At(value = "INVOKE", target = "Ljava/util/Set;toArray(Ljava/util/function/IntFunction;)[Ljava/lang/Object;"), remap = false)
    private Object[] rustcore$due(Set<Object> nets, IntFunction<Object[]> type) {
        return nets instanceof WireIndex.Nets n ? n.due(type.apply(0)) : nets.toArray(type);
    }
}
