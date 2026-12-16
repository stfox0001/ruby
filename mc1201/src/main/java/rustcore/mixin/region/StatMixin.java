package rustcore.mixin.region;

import java.util.Map;
import net.minecraft.stats.Stat;
import net.minecraft.stats.StatFormatter;
import net.minecraft.stats.StatType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.region.Phase;
import rustcore.region.Why;

/** One plain map for the whole server, which grows when a shield or totem is used for the first time. */
@Mixin(StatType.class)
abstract class StatMixin<T> {
    @Shadow
    @Final
    private Map<T, Stat<T>> map;

    @Inject(method = "get(Ljava/lang/Object;Lnet/minecraft/stats/StatFormatter;)Lnet/minecraft/stats/Stat;", at = @At("HEAD"))
    private void rustcore$stat(T value, StatFormatter formatter, CallbackInfoReturnable<Stat<T>> cir) {
        if (!map.containsKey(value)) Phase.hold(Why.LAZY);
    }
}
