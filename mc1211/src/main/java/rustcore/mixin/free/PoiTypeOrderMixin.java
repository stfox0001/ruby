package rustcore.mixin.free;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Free mode, with PoiTypeHashMixin: Lithium-family ai.poi replaces PoiSection.byType with a Reference2ReferenceOpenHashMap, which hashes
 * the POI type holders by System.identityHashCode, so a search over several types (the job sites of AcquirePoi) still met them in an
 * order that changes from run to run. Such a map becomes an Object2ObjectOpenHashMap here, which uses the holders' key hash. Priority
 * 1500: this callback runs after the mod's own one at the end of the constructor. A vanilla HashMap is kept.
 */
@Mixin(value = PoiSection.class, priority = 1500)
abstract class PoiTypeOrderMixin {
    @Shadow
    @Final
    @Mutable
    private Map<Holder<PoiType>, Set<PoiRecord>> byType;

    @Inject(method = "<init>(Ljava/lang/Runnable;ZLjava/util/List;)V", at = @At("RETURN"))
    private void rustcore$keyOrder(Runnable setDirty, boolean valid, List<PoiRecord> records, CallbackInfo ci) {
        if (!(byType instanceof Reference2ReferenceOpenHashMap)) return;
        // Filled in key order: an open hash map places colliding keys by the order they come in, and the old map gives them in identity order.
        List<Map.Entry<Holder<PoiType>, Set<PoiRecord>>> entries = new java.util.ArrayList<>(byType.entrySet());
        entries.sort(java.util.Comparator.comparing(e -> e.getKey().unwrapKey().map(k -> k.identifier().toString()).orElse("")));
        Map<Holder<PoiType>, Set<PoiRecord>> map = new Object2ObjectOpenHashMap<>();
        for (Map.Entry<Holder<PoiType>, Set<PoiRecord>> e : entries) map.put(e.getKey(), e.getValue());
        byType = map;
    }
}
