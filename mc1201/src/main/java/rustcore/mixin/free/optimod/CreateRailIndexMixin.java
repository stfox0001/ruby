package rustcore.mixin.free.optimod;

import java.util.Collection;
import java.util.Map;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.mods.RailIndex;

/** Track crossings are searched near the new edge only (RailIndex); Create's own tests decide as before. */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.TrackGraph", remap = false)
abstract class CreateRailIndexMixin {
    @Shadow(remap = false) @Mutable Map<Object, Object> nodes;
    @Shadow(remap = false) Map<Object, Map<Object, Object>> connectionsByNode;
    @Unique private AABB rustcore$query;

    @Inject(method = "<init>(Ljava/util/UUID;)V", at = @At("TAIL"), remap = false)
    private void rustcore$index(CallbackInfo ci) {
        if (RailIndex.ON) nodes = new RailIndex.Nodes(nodes, connectionsByNode);
    }

    @Inject(method = "connectNodes", at = @At("HEAD"), remap = false)
    private void rustcore$query(LevelAccessor level, @Coerce Object location, @Coerce Object to, @Coerce Object turn, CallbackInfo ci) {
        rustcore$query = RailIndex.query(location, to, turn);
    }

    @Redirect(method = "connectNodes", at = @At(value = "INVOKE", target = "Ljava/util/Map;values()Ljava/util/Collection;", ordinal = 1), remap = false)
    private Collection<?> rustcore$near(Map<?, ?> nodes) {
        return RailIndex.nodes(nodes, rustcore$query);
    }

    @Inject(method = "putConnection", at = @At("HEAD"), remap = false)
    private void rustcore$put(@Coerce Object node, @Coerce Object other, @Coerce Object edge, CallbackInfoReturnable<Boolean> cir) {
        if (nodes instanceof RailIndex.Nodes n) n.added(node, other, edge);
    }

    @Inject(method = "transferAll", at = @At("HEAD"), remap = false)
    private void rustcore$all(@Coerce Object to, CallbackInfo ci) {
        if (((CreateRailIndexMixin) to).nodes instanceof RailIndex.Nodes n) connectionsByNode.forEach(n::added);
    }

    @Inject(method = "transfer", at = @At("HEAD"), remap = false)
    private void rustcore$one(LevelAccessor level, @Coerce Object node, @Coerce Object to, CallbackInfo ci) {
        if (((CreateRailIndexMixin) to).nodes instanceof RailIndex.Nodes n) n.added(node, connectionsByNode.get(node));
    }
}
